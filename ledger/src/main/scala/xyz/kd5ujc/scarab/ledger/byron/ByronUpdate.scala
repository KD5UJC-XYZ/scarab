// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import xyz.kd5ujc.scarab.ledger.DecodeField
import xyz.kd5ujc.scarab.ledger.LedgerDecodeError
import cats.syntax.all.*
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{CborRead, ProviderDefect}

/** An update proposal: a protocol version with parameter changes, a software version, metadata.
  * @param metadata
  *   the installer metadata, `Map SystemTag InstallerHash`: each system tag's installer hash
  *   (`Update/Proposal.hs:216`, cardano-ledger f649f975)
  */
final case class ByronProposal(
    raw: Bytes,
    id: Bytes,
    version: ByronVersion,
    update: ByronParamsUpdate,
    softwareName: String,
    softwareNumber: BigInt,
    metadata: Map[String, Bytes],
    signedBody: Bytes,
    issuer: Bytes,
    signature: Bytes
)

/** A vote for a proposal (the decision bit was removed from the format; every vote is a yes). */
final case class ByronVote(voter: Bytes, proposalId: Bytes, rawProposalId: Bytes, signature: Bytes)

/** The update payload of a block: an optional proposal and votes. `raw` is what the header's proof
  * covers.
  */
final case class UpdatePayload(
    raw: Bytes,
    proposal: Option[ByronProposal],
    votes: Vector[ByronVote]
)

object UpdatePayload:
  val empty: UpdatePayload = UpdatePayload(Bytes.empty, None, Vector.empty)

  private[byron] def proposal(n: Node): Either[LedgerDecodeError, ByronProposal] =
    CborRead.arrayN(n, 7, DecodeField.UpdateProposal).flatMap { xs =>
      for
        version <- ByronVersion.decode(xs(0)).leftMap(LedgerDecodeError.Version(_))
        update <- ByronParamsUpdate.decode(xs(1))
        sv <- CborRead.arrayN(xs(2), 2, DecodeField.SoftwareVersion)
        name <- CborRead.text(sv(0), DecodeField.SoftwareName)
        number <- CborRead.uint(sv(1), DecodeField.SoftwareNumber)
        // the metadata and the attributes as the reference reads them, as the fetched body's
        // transport check does (`ByronTransport`): the keys are decoded, not only counted
        metadata <- ByronTransport.installerMetadata(xs(3))
        _ <- ByronTransport.emptyAttributes(xs(4), DecodeField.ProposalAttributes)
        // a `VerificationKey` with `decodeBytesCanonical`, a `Signature` with plain `decodeBytes`
        // (`Update/Proposal.hs:157-173`, cardano-ledger f649f975)
        issuer <- ByronTransport.verificationKey(xs(5), DecodeField.ProposalIssuer)
        signature <- CborRead.bytesN(xs(6), 64, DecodeField.ProposalSignature)
      yield ByronProposal(
        n.original,
        Blake2b.hash256.hash(n.original),
        version,
        update,
        name,
        number,
        metadata,
        ByronCbor.of(0x85) ++ xs.take(5).foldLeft(Bytes.empty)(_ ++ _.original),
        issuer,
        signature
      )
    }

  // `Update/Vote.hs:199-209`, cardano-ledger f649f975: the voter's `VerificationKey` with
  // `decodeBytesCanonical`, the proposal id and the `Signature` with plain `decodeBytes`
  private[byron] def vote(n: Node): Either[LedgerDecodeError, ByronVote] =
    CborRead.arrayN(n, 4, DecodeField.UpdateVote).flatMap { xs =>
      (
        ByronTransport.verificationKey(xs(0), DecodeField.Voter),
        CborRead.bytesN(xs(1), 32, DecodeField.VotedProposal),
        CborRead.bool(xs(2), DecodeField.VoteDecision),
        CborRead.bytesN(xs(3), 64, DecodeField.VoteSignature)
      ).mapN((voter, id, _, sig) => ByronVote(voter, id, xs(1).original, sig))
    }

  def decode(n: Node): Either[LedgerDecodeError, UpdatePayload] =
    CborRead.arrayN(n, 2, DecodeField.UpdatePayload).flatMap { xs =>
      for
        maybe <- CborRead.array(xs(0), DecodeField.UpdateProposal)
        p <- maybe match
          case Vector()  => Right(None)
          case Vector(x) => proposal(x).map(Some(_))
          case _ => Left(LedgerDecodeError.AtMostOne(DecodeField.UpdateProposals, maybe.size))
        votes <- CborRead.array(xs(1), DecodeField.UpdateVotes).flatMap(_.traverse(vote))
      yield UpdatePayload(n.original, p, votes)
    }

/** Why an update proposal, vote or endorsement is refused. */
enum UpdateError:
  case InvalidProposer(proposer: Bytes)
  case InvalidSignature
  case NullUpdateProposal
  case DuplicateProtocolVersion(version: ByronVersion)
  case InvalidProtocolVersion(version: ByronVersion, adopted: ByronVersion)
  case ProposalTooLarge(max: BigInt, actual: BigInt)
  case MaxBlockSizeTooLarge(max: BigInt, actual: BigInt)
  case MaxTxSizeTooLarge(max: BigInt, actual: BigInt)
  case InvalidScriptVersion(adopted: BigInt, proposed: BigInt)
  case DuplicateSoftwareVersion(name: String)
  case InvalidSoftwareVersion(name: String, number: BigInt)

  /** A system tag of the installer metadata is refused (`SystemTagError`). */
  case SystemTagError(cause: xyz.kd5ujc.scarab.ledger.byron.SystemTagError)

  /** The software version's application name is refused (`SoftwareVersionError`). */
  case SoftwareVersionError(cause: xyz.kd5ujc.scarab.ledger.byron.SoftwareVersionError)
  case VotingProposalNotRegistered(id: Bytes)
  case VoterNotDelegate(voter: Bytes)
  case VoteAlreadyCast(delegator: Bytes)
  case MultipleProposalsForProtocolVersion(version: ByronVersion)

  def message: String = this match
    case InvalidProposer(p)          => s"proposer ${p.hex.take(16)} is not a delegate"
    case InvalidSignature            => "update signature rejected"
    case NullUpdateProposal          => "update proposal changes nothing"
    case DuplicateProtocolVersion(v) => s"protocol version ${v.render} is already proposed"
    case InvalidProtocolVersion(v, a) =>
      s"protocol version ${v.render} cannot follow the adopted ${a.render}"
    case ProposalTooLarge(m, a)       => s"proposal of $a bytes exceeds $m"
    case MaxBlockSizeTooLarge(m, a)   => s"proposed block size $a exceeds twice $m"
    case MaxTxSizeTooLarge(m, a)      => s"proposed tx size $a is not below the block size $m"
    case InvalidScriptVersion(a, p)   => s"script version $p cannot follow $a"
    case DuplicateSoftwareVersion(n)  => s"software $n is already proposed"
    case InvalidSoftwareVersion(n, v) => s"software $n version $v is not the next"
    case SystemTagError(c) =>
      c match
        case xyz.kd5ujc.scarab.ledger.byron.SystemTagError.NotAscii(t) =>
          s"system tag \"$t\" contains non-ascii characters"
        case xyz.kd5ujc.scarab.ledger.byron.SystemTagError.TooLong(t) =>
          s"system tag \"$t\" exceeds ${xyz.kd5ujc.scarab.ledger.byron.SystemTagError.MaxLength} characters"
    case SoftwareVersionError(
          xyz.kd5ujc.scarab.ledger.byron.SoftwareVersionError.ApplicationName(c)
        ) =>
      c match
        case ApplicationNameError.TooLong(n) =>
          s"application name \"$n\" exceeds ${ApplicationNameError.MaxLength} characters"
        case ApplicationNameError.NotAscii(n) =>
          s"application name \"$n\" contains non-ascii characters"
    case VotingProposalNotRegistered(i) => s"vote for unregistered proposal ${i.hex.take(16)}"
    case VoterNotDelegate(v)            => s"voter ${v.hex.take(16)} is not a delegate"
    case VoteAlreadyCast(d)             => s"genesis key ${d.hex.take(16)} already voted"
    case MultipleProposalsForProtocolVersion(v) =>
      s"several proposals for protocol version ${v.render}"

final case class CandidateUpdate(slot: BigInt, version: ByronVersion, params: ByronParams)
final case class ProtocolProposal(version: ByronVersion, params: ByronParams)

/** An application's version (`ApplicationVersion`, `Validation/Registration.hs:99-104`,
  * cardano-ledger f649f975): its number, the slot at which its proposal was confirmed, and the
  * installer metadata of that proposal.
  */
final case class AppVersion(number: BigInt, slot: BigInt, metadata: Map[String, Bytes])

/** A registered software update (`SoftwareUpdateProposal`, `Validation/Registration.hs:162-165`):
  * the application's name and proposed number, and the proposal's installer metadata.
  */
final case class SoftwareProposal(name: String, number: BigInt, metadata: Map[String, Bytes])

/** The update-interface state (`Update.Validation.Interface.State`, `Interface.hs:109-133`,
  * cardano-ledger f649f975), less its `currentEpoch`: only `initialState` writes it, with 0
  * (`Interface.hs:225-238`), and no rule changes it, so the state has no use for it (its encoding,
  * `ByronUpdateInterface`, writes the 0).
  */
final case class UpdateState(
    adoptedVersion: ByronVersion,
    adoptedParams: ByronParams,
    candidates: Vector[CandidateUpdate],
    appVersions: Map[String, AppVersion],
    registeredProtocol: Map[Bytes, ProtocolProposal],
    registeredSoftware: Map[Bytes, SoftwareProposal],
    confirmed: Map[Bytes, BigInt],
    votes: Map[Bytes, Set[Bytes]],
    endorsements: Set[(ByronVersion, Bytes)],
    registrationSlot: Map[Bytes, BigInt]
)

object ByronUpdate:
  extension [A](result: Either[UpdateError | ProviderDefect, A])
    /** The refusal as the enclosing rule's, a provider defect as itself. */
    def refusedAs[E](refusal: UpdateError => E): Either[E | ProviderDefect, A] = result match
      case Right(a)                => Right(a)
      case Left(e: UpdateError)    => Left(refusal(e))
      case Left(d: ProviderDefect) => Left(d)

  /** What the rules read: the protocol magic bytes, `k`, the slot and the delegation map. */
  final case class Env(
      magicId: BigInt,
      magic: Bytes,
      k: BigInt,
      slot: BigInt,
      genesisKeys: Int,
      delegation: Map[Bytes, Bytes],
      signatures: ByronSig.Verifier = ByronSig.Standard
  ):
    def delegatorOf(delegate: Bytes): Option[Bytes] =
      delegation.collectFirst { case (g, d) if d == delegate => g }
    def isDelegate(h: Bytes): Boolean = delegation.valuesIterator.contains(h)

  def initial(params: ByronParams): UpdateState =
    UpdateState(
      ByronVersion.zero,
      params,
      Vector.empty,
      Map.empty,
      Map.empty,
      Map.empty,
      Map.empty,
      Map.empty,
      Set.empty,
      Map.empty
    )

  private val MainnetStagingMagic = BigInt(633343913)

  // ---------------------------------------------------------------- proposals

  def registerProposal(
      env: Env,
      st: UpdateState,
      p: ByronProposal
  ): Either[UpdateError | ProviderDefect, UpdateState] =
    val proposer = ByronCbor.keyHash(p.issuer)
    val adopted = st.adoptedParams
    val protocolChanged = !(p.version == st.adoptedVersion && p.update(adopted) == adopted)
    val softwareChanged =
      appVersion(st, p.softwareName).forall(_.number != p.softwareNumber)
    val exempt = env.magicId == MainnetStagingMagic &&
      (env.slot == BigInt(969188) || env.slot == BigInt(1915231))
    for
      _ <- Either.cond(env.isDelegate(proposer), (), UpdateError.InvalidProposer(proposer))
      signed <- ByronSig
        .verify(
          p.issuer,
          p.signature,
          ByronSig.tag(ByronSig.SignUpdateProposal, env.magic) ++ p.signedBody,
          env.signatures
        )
        .leftWiden[UpdateError | ProviderDefect]
      _ <- Either.cond(signed, (), UpdateError.InvalidSignature)
      _ <- Either.cond(
        protocolChanged || softwareChanged || exempt,
        (),
        UpdateError.NullUpdateProposal
      )
      protocol <-
        if protocolChanged then registerProtocol(st, p) else Right(st.registeredProtocol)
      software <-
        if softwareChanged then registerSoftware(st, p) else Right(st.registeredSoftware)
    yield st.copy(
      registeredProtocol = protocol,
      registeredSoftware = software,
      registrationSlot = st.registrationSlot.updated(p.id, env.slot)
    )

  private def registerProtocol(
      st: UpdateState,
      p: ByronProposal
  ): Either[UpdateError, Map[Bytes, ProtocolProposal]] =
    val adopted = st.adoptedParams
    val proposed = p.update(adopted)
    // pvCanFollow, Validation/Registration.hs:489-499 (ledger f649f97). Components are bounded.
    val canFollow =
      val a = st.adoptedVersion
      val v = p.version
      Ordering[ByronVersion].lt(a, v) && ((v.major - a.major) match
        case 0 => v.minor == a.minor + 1
        case 1 => v.minor == 0
        case _ => false)
    for
      _ <- Either.cond(
        !st.registeredProtocol.valuesIterator.exists(_.version == p.version),
        (),
        UpdateError.DuplicateProtocolVersion(p.version)
      )
      _ <- Either.cond(
        canFollow,
        (),
        UpdateError.InvalidProtocolVersion(p.version, st.adoptedVersion)
      )
      _ <- Either.cond(
        BigInt(p.raw.size) <= adopted.maxProposalSize,
        (),
        UpdateError.ProposalTooLarge(adopted.maxProposalSize, p.raw.size)
      )
      _ <- Either.cond(
        proposed.maxBlockSize <= 2 * adopted.maxBlockSize,
        (),
        UpdateError.MaxBlockSizeTooLarge(adopted.maxBlockSize, proposed.maxBlockSize)
      )
      _ <- Either.cond(
        proposed.maxTxSize < proposed.maxBlockSize,
        (),
        UpdateError.MaxTxSizeTooLarge(proposed.maxBlockSize, proposed.maxTxSize)
      )
      _ <- Either.cond(
        ByronWords.scriptVersionDiff(proposed.scriptVersion, adopted.scriptVersion) <= 1,
        (),
        UpdateError.InvalidScriptVersion(adopted.scriptVersion, proposed.scriptVersion)
      )
    yield st.registeredProtocol.updated(p.id, ProtocolProposal(p.version, proposed))

  // The two lookups by application name are kept sites of STR-3 (#1035). The reference's name is a type of its
  // own (`newtype ApplicationName`, `Cardano/Chain/Update/ApplicationName.hs:41-43`, cardano-ledger f649f975);
  // here it is the `String` key of the update state, as the persisted sidecar holds it, and a type for it
  // would change the sidecar codec's shape, so it waits for a format change (FMT-1).
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  private def appVersion(st: UpdateState, name: String): Option[AppVersion] =
    st.appVersions.get(name)

  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  private def softwareRegistered(st: UpdateState, name: String): Boolean =
    st.registeredSoftware.valuesIterator.exists(_.name == name)

  private def registerSoftware(
      st: UpdateState,
      p: ByronProposal
  ): Either[UpdateError, Map[Bytes, SoftwareProposal]] =
    val follows = appVersion(st, p.softwareName) match
      case None    => p.softwareNumber == 0 || p.softwareNumber == 1
      case Some(a) => p.softwareNumber == ByronWords.nextSoftwareVersion(a.number)
    // `registerSoftwareUpdate` (`Validation/Registration.hs:553-585`, cardano-ledger f649f975), in
    // its order: each system tag of the metadata in key order (`M.keys`, ascending `Text`, so by
    // UTF-8 bytes), no registered proposal of the application, the application name, the version
    for
      _ <- p.metadata.keys.toVector
        .sortBy(t => Bytes.fromArray(t.getBytes(java.nio.charset.StandardCharsets.UTF_8)))
        .traverse_(t => xyz.kd5ujc.scarab.ledger.byron.SystemTagError.check(t))
        .leftMap(UpdateError.SystemTagError(_))
      _ <- Either.cond(
        !softwareRegistered(st, p.softwareName),
        (),
        UpdateError.DuplicateSoftwareVersion(p.softwareName)
      )
      _ <- xyz.kd5ujc.scarab.ledger.byron.SoftwareVersionError
        .check(p.softwareName)
        .leftMap(UpdateError.SoftwareVersionError(_))
      _ <- Either.cond(
        follows,
        (),
        UpdateError.InvalidSoftwareVersion(p.softwareName, p.softwareNumber)
      )
    // the proposal's metadata is registered with it (`registerSoftwareUpdate`,
    // `Validation/Registration.hs:578-585`)
    yield st.registeredSoftware.updated(
      p.id,
      SoftwareProposal(p.softwareName, p.softwareNumber, p.metadata)
    )

  // ---------------------------------------------------------------- votes

  /** `registerVote` (`Update/Validation/Voting.hs`), which the mempool runs on a submitted vote.
    * [[registerVotes]], a block's, goes on to the software of confirmed proposals.
    */
  def registerVote(
      env: Env,
      st: UpdateState,
      v: ByronVote
  ): Either[UpdateError | ProviderDefect, UpdateState] =
    val voter = ByronCbor.keyHash(v.voter)
    val signed = ByronCbor.of(0x82) ++ v.rawProposalId ++ ByronCbor.of(0xf5)
    for
      _ <- Either.cond(
        st.registrationSlot.contains(v.proposalId),
        (),
        UpdateError.VotingProposalNotRegistered(v.proposalId)
      )
      delegator <- env.delegatorOf(voter).toRight(UpdateError.VoterNotDelegate(voter))
      _ <- Either.cond(
        !st.votes.getOrElse(v.proposalId, Set.empty).contains(delegator),
        (),
        UpdateError.VoteAlreadyCast(delegator)
      )
      verified <- ByronSig
        .verify(
          v.voter,
          v.signature,
          ByronSig.tag(ByronSig.SignUpdateVote, env.magic) ++ signed,
          env.signatures
        )
        .leftWiden[UpdateError | ProviderDefect]
      _ <- Either.cond(verified, (), UpdateError.InvalidSignature)
    yield
      val votes = st.votes.updated(
        v.proposalId,
        st.votes.getOrElse(v.proposalId, Set.empty) + delegator
      )
      val threshold = st.adoptedParams.adoptionThreshold(env.genesisKeys)
      val confirmed =
        if votes(v.proposalId).sizeIs >= threshold && !st.confirmed.contains(v.proposalId) then
          st.confirmed.updated(v.proposalId, env.slot)
        else st.confirmed
      st.copy(votes = votes, confirmed = confirmed)

  def registerVotes(
      env: Env,
      st: UpdateState,
      votes: Vector[ByronVote]
  ): Either[UpdateError | ProviderDefect, UpdateState] =
    votes
      .foldLeftM[[A] =>> Either[UpdateError | ProviderDefect, A], UpdateState](st)(
        registerVote(env, _, _)
      )
      .map { after =>
        val confirmedSoftware = after.registeredSoftware.view.filterKeys(after.confirmed.contains)
        // a confirmed proposal's application version carries its metadata (`registerVotes`,
        // `Interface.hs:336-345`)
        val appVersions = confirmedSoftware.values.map { software =>
          software.name -> AppVersion(software.number, env.slot, software.metadata)
        }.toMap
        after.copy(
          appVersions = after.appVersions ++ appVersions,
          registeredSoftware = after.registeredSoftware.removedAll(after.confirmed.keys)
        )
      }

  // ---------------------------------------------------------------- endorsements

  def registerEndorsement(
      env: Env,
      st: UpdateState,
      version: ByronVersion,
      endorser: Bytes
  ): Either[UpdateError, UpdateState] =
    val matching = st.registeredProtocol.filter(_._2.version == version).toList
    val endorsements =
      env.delegatorOf(endorser).fold(st.endorsements)(g => st.endorsements + ((version, g)))
    def stable(id: Bytes) = st.confirmed
      .get(id)
      .exists(s => ByronWords.addSlotCount(ByronWords.slotSecurityParam(env.k), s) <= env.slot)
    val afterEndorsement: Either[UpdateError, UpdateState] = matching match
      case Nil => Right(st)
      case (id, proposal) :: Nil =>
        if !stable(id) then Right(st)
        else if endorsements.count(_._1 == version) >= st.adoptedParams.adoptionThreshold(
            env.genesisKeys
          )
        then
          val candidate = CandidateUpdate(env.slot, version, proposal.params)
          val candidates = st.candidates match
            case head +: _ if Ordering[ByronVersion].lt(head.version, version) =>
              candidate +: st.candidates
            case Vector() => Vector(candidate)
            case other    => other
          Right(st.copy(candidates = candidates, endorsements = endorsements))
        else Right(st.copy(endorsements = endorsements))
      case _ => Left(UpdateError.MultipleProposalsForProtocolVersion(version))
    afterEndorsement.map { after =>
      val ttl = st.adoptedParams.updateProposalTtl
      val keep = after.registrationSlot
        .filter((_, s) => env.slot <= ByronWords.addSlotCount(ttl, s))
        .keySet ++
        after.confirmed.keySet
      val protocol = after.registeredProtocol.view.filterKeys(keep.contains).toMap
      val versions = protocol.values.map(_.version).toSet
      after.copy(
        registeredProtocol = protocol,
        registeredSoftware = after.registeredSoftware.view.filterKeys(keep.contains).toMap,
        votes = after.votes.view.filterKeys(keep.contains).toMap,
        endorsements = after.endorsements.filter(e => versions.contains(e._1)),
        registrationSlot = after.registrationSlot.view.filterKeys(keep.contains).toMap
      )
    }

  /** `registerUpdate`: the proposal of the block, its votes, then the block's own endorsement. */
  def register(
      env: Env,
      st: UpdateState,
      payload: UpdatePayload,
      version: ByronVersion,
      issuer: Bytes
  ): Either[UpdateError | ProviderDefect, UpdateState] =
    for
      withProposal <- payload.proposal.fold(Right(st))(registerProposal(env, st, _))
      withVotes <- registerVotes(env, withProposal, payload.votes)
      done <- registerEndorsement(env, withVotes, version, issuer)
    yield done

  // ---------------------------------------------------------------- epochs

  /** `registerEpoch` / `tryBumpVersion`: entering `epoch`, the newest candidate that has been
    * stable for `4k` slots becomes the adopted protocol; adopting resets the proposal state.
    */
  def registerEpoch(st: UpdateState, k: BigInt, epochSlots: BigInt, epoch: BigInt): UpdateState =
    val firstSlot = epoch * epochSlots
    st.candidates.find(c =>
      ByronWords.addSlotCount(ByronWords.updateStabilityParam(k), c.slot) <= firstSlot
    ) match
      case Some(c) if c.version != st.adoptedVersion =>
        st.copy(
          adoptedVersion = c.version,
          adoptedParams = c.params,
          candidates = Vector.empty,
          registeredProtocol = Map.empty,
          registeredSoftware = Map.empty,
          confirmed = Map.empty,
          votes = Map.empty,
          endorsements = Set.empty,
          registrationSlot = Map.empty
        )
      case _ => st
