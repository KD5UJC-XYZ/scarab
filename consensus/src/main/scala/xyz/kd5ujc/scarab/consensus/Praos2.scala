// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import scala.collection.immutable.SortedMap
import cats.{Eq, Show}
import cats.derived.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.state.PraosState
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold
import xyz.kd5ujc.scarab.ledger.{
  EbAnnouncement,
  EnvelopeError,
  EpochGeometry,
  Header,
  LeiosHeader,
  Nonce,
  OCertError,
  Praos2Defect,
  Praos2Error,
  PraosError,
  ProviderDefect,
  WhyNotCertifiable
}
import xyz.kd5ujc.scarab.ledger.OCertRules.refusedAs
import xyz.kd5ujc.scarab.ledger.state.{
  BlockIssuer,
  BlockNo,
  Diff,
  EpochNo,
  Hash32,
  KeyHash,
  LeiosCommitteeError,
  LeiosSeating,
  LeiosVoteKeys,
  ProtVer,
  SnapShot,
  SnapShots,
  SlotNo,
  StakePool,
  VRFVerKeyHash,
  VocabError,
  Word64,
  WithOrigin
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word32}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Praos with the Leios overlay, at consensus 2416493b. These pure header rules consume a ledger
  * forecast supplied by their caller; they neither apply Dijkstra transactions nor persist state.
  * The public node's era activation and forecast production belong to the Dijkstra integration.
  */
object Praos2:
  /** The native header rules read the stored rational share and VRF hash, not the coin amount
    * (which also includes proposal deposits) or BLS key of `IndividualPoolStake` (cardano-ledger
    * 9df9f98c, `State/PoolDistr.hs:54-67`).
    */
  final case class PoolStake(share: Rational, vrf: VRFVerKeyHash)

  /** The fields of PolyPraosLedgerView read by header validation (Praos2.hs:136-159 and
    * Praos/Views.hs:70-93, ouroboros-consensus 2416493b), and `plvMaxEbTxsSize`, the bound on the
    * bytes of the transactions an endorser block references (Praos/Views.hs:90-91), which the Leios
    * fetch reads (`getLeiosMaxEbTxsSizeFromView`, `Shelley/Ledger/Leios.hs:161-163`), and the
    * committee and its quorum (`plvCommittee`, `plvQuorumStakeThreshold`, Praos/Views.hs:79-80),
    * which no header predicate consults: the certificate precheck reads them from the view its
    * certifying block's predecessor was validated against (`getLeiosCommitteeFromView`,
    * `Shelley/Ledger/Ledger.hs:980-993`; `precheckLeiosCert`, `ChainDB/Impl/ChainSel.hs:762-835`).
    */
  final case class LedgerView(
      pools: Map[KeyHash[StakePool], PoolStake],
      maxHeaderSize: Word16,
      maxBodySize: Word32,
      protocolVersion: ProtVer,
      announcementPeriodMillis: Word32,
      votePeriodMillis: Word32,
      diffusionPeriodMillis: Word32,
      maxEbReferencesSize: Word32,
      maxEbTxsSize: Word32,
      committee: CommitteeSeats,
      quorum: Rational
  )

  /** The committee of a view (`plvCommittee`): the set snapshot's, or the one the old mark seats as
    * the next epoch's set. The reference's mark memoizes that committee when it is taken
    * (`mkMarkSnapShot`, cardano-ledger 9df9f98c `State/SnapShots.hs:453-467`) and the rotation into
    * the set moves it over (`mkSetSnapShot`, `:544-550`), so it is seated once per mark. Here the
    * mark is kept and the committee seated when it is read ([[LeiosCommitteeSelection.ofMark]]): no
    * header forecast seats it, and each claim decided on it seats it again (a Gap of issue 1566).
    */
  enum CommitteeSeats:
    case Seated(seats: LeiosSeating)
    case OfMark(mark: SnapShot, layout: SnapShots.Layout.Leios, keys: LeiosVoteKeys)

    /** The committee and its seats' voting keys, of the network's vote scheme
      * ([[LeiosVoteKeys.markSeating]] for the mark's).
      */
    def committee: Either[LeiosCommitteeError, LeiosSeating] = this match
      case Seated(c)                  => Right(c)
      case OfMark(mark, layout, keys) => LeiosVoteKeys.markSeating(keys, mark, layout)

  /** The epoch queries made by tick, certification and nonce freezing. A forecast failure is no
    * verdict on the header, as the reference's PastHorizonException is not a validation refusal.
    */
  trait EpochInfo:
    def epochOf(slot: SlotNo): Either[Praos2Defect, EpochNo]
    def firstSlot(epoch: EpochNo): Either[Praos2Defect, SlotNo]
    def epochSize(epoch: EpochNo): Either[Praos2Defect, Word64]
    def slotLengthMillis(slot: SlotNo): Either[Praos2Defect, BigInt]

  object EpochInfo:
    /** The fixed Shelley-era geometry used by the maintained testnet capture. */
    def fromGeometry(geometry: EpochGeometry): EpochInfo = new EpochInfo:
      def epochOf(slot: SlotNo): Either[Praos2Defect, EpochNo] =
        Right(EpochNo.fromUnsigned(geometry.epochOf(slot.toBigInt).toLong))
      def firstSlot(epoch: EpochNo): Either[Praos2Defect, SlotNo] =
        Right(SlotNo.fromUnsigned(geometry.firstSlot(epoch.toBigInt).toLong))
      def epochSize(epoch: EpochNo): Either[Praos2Defect, Word64] =
        Right(Word64.fromUnsigned(geometry.epochSlots(epoch.toBigInt).toLong))
      def slotLengthMillis(slot: SlotNo): Either[Praos2Defect, BigInt] =
        Right(
          if geometry.isByronSlot(slot.toBigInt) then geometry.byron.slotLengthMillis
          else BigInt(geometry.slotLengthMillis)
        )

  final case class Config(praos: PraosConfig, maxMajor: Word64, epochInfo: EpochInfo)

  /** Only the immediate predecessor's announcement is retained (PolyPraos.hs:307-335,665-668,
    * ouroboros-consensus 2416493b).
    */
  final case class AnnouncedBy(issuer: KeyHash[BlockIssuer], announcement: EbAnnouncement)

  object AnnouncedBy:
    given Eq[AnnouncedBy] = Eq.fromUniversalEquals
    given Show[AnnouncedBy] = Show.fromToString

  /** What the next header may certify: the announcement of the last applied header, or why there is
    * none (`Strict.Either WhyNotCertifiable LeiosAnnouncement`, `praosStateLeiosAnnouncement`,
    * PolyPraos.hs:346-347, ouroboros-consensus e22007791db8).
    */
  enum Certifiable derives CanEqual:
    case Announced(by: AnnouncedBy)
    case NotCertifiable(why: WhyNotCertifiable)

    def announcement: Option[AnnouncedBy] = this match
      case Announced(by)     => Some(by)
      case NotCertifiable(_) => None

  object Certifiable:
    given Eq[Certifiable] = Eq.fromUniversalEquals
    given Show[Certifiable] = Show.fromToString

    /** `markUncertifiable` (PolyPraos.hs:430-434, e22007791db8): after crossing a boundary that
      * rules out certifying the pending announcement, keep the more specific reason.
      */
    def markUncertifiable(why: WhyNotCertifiable)(c: Certifiable): Certifiable = c match
      case Announced(_)       => NotCertifiable(why)
      case NotCertifiable(w0) => NotCertifiable(w0.combine(why))

    /** What a header leaves certifiable: its announcement, or nothing announced
      * (`reupdateChainDepStatePolyPraos`, PolyPraos.hs:712-719, e22007791db8).
      */
    def afterHeader(announcement: Option[AnnouncedBy]): Certifiable =
      announcement.fold(NotCertifiable(WhyNotCertifiable.NothingAnnounced))(Announced(_))

  /** `PolyPraosState (Praos2 c)` (PolyPraos.hs:330-347, ouroboros-consensus e22007791db8), the
    * chain-dependent state of Praos2 (`Praos2.hs:117`): the eight fields of Praos and what the next
    * header may certify.
    */
  final case class State(praos: PraosState, certifiable: Certifiable, lastOpCerts: LastOpCerts)
      derives Eq,
        Show,
        Diff:
    /** The announcement the next header may certify, if any. */
    def announcement: Option[AnnouncedBy] = certifiable.announcement

  /** The operational certificate of a pool's last block on the chain, beside its counter in
    * [[PraosState.ocertCounters]]: the hot key and the KES period it starts in. Only a header in
    * the form of operational certificate reuse of Dingo's post-quantum prototype records one
    * ([[Header.OpCert.Auth]]), and a header that reuses a certificate is valid only where this is
    * that certificate ([[reuse]]). The reference builds have no such state: on their networks no
    * header records one and the map stays empty.
    */
  final case class LastOpCert(hotVkey: Hash32, kesPeriod: Word64)

  object LastOpCert:
    given Eq[LastOpCert] = Eq.fromUniversalEquals
    given Show[LastOpCert] = Show.fromToString

  /** Each pool's [[LastOpCert]]. A pool without one has issued no block in the reuse form on this
    * chain since the state began: at genesis, at the crossing into Dijkstra, or in a state read
    * from a database that held none.
    */
  type LastOpCerts = SortedMap[KeyHash[BlockIssuer], LastOpCert]

  object LastOpCerts:
    val empty: LastOpCerts =
      SortedMap.empty(using cats.Order[KeyHash[BlockIssuer]].toOrdering)

  object State:
    /** A state in which no pool's last certificate is known. */
    def apply(praos: PraosState, certifiable: Certifiable): State =
      State(praos, certifiable, LastOpCerts.empty)

    /** The state after a header that announced `announcement`, or nothing
      * ([[Certifiable.afterHeader]]), in which no pool's last certificate is known.
      */
    def apply(praos: PraosState, announcement: Option[AnnouncedBy]): State =
      State(praos, Certifiable.afterHeader(announcement), LastOpCerts.empty)

    /** The new-epoch branch of `tickChainDepStatePolyPraos` (PolyPraos.hs:597-635,
      * ouroboros-consensus e22007791db8): the epoch nonce is the candidate combined with the last
      * epoch block nonce, the previous epoch nonce the old epoch nonce, the last epoch block nonce
      * the lab nonce, and the pending announcement is marked `AnnouncedInPreviousEpoch`, since an
      * endorser block may not be certified across an epoch boundary.
      */
    def newEpoch(s: State): State =
      val p = s.praos
      State(
        p.copy(
          epochNonce = p.candidateNonce.combine(p.lastEpochBlockNonce),
          previousEpochNonce = p.epochNonce,
          lastEpochBlockNonce = p.labNonce
        ),
        Certifiable.markUncertifiable(WhyNotCertifiable.AnnouncedInPreviousEpoch)(s.certifiable),
        s.lastOpCerts
      )

  /** `OCINStaleness` (`Storage/LedgerDB/Forker.hs`, ouroboros-consensus 2416493b): whether a
    * relayed announcement's counter is at least the one the immutable tip recorded for its issuer,
    * so that it is processed and relayed, or below it or unrecorded, so that it is accepted from
    * the peer and neither.
    */
  enum OcinStaleness derives CanEqual:
    case Fresh, Stale

  final case class Tip(hash: Bytes, blockNo: BlockNo, slot: SlotNo)
  final case class ChainState(tip: Option[Tip], protocol: State)
  final case class Ticked private[consensus] (chain: ChainState, ledger: LedgerView)

  type Failure = Praos2Error | Praos2Defect | ProviderDefect

  /** `tickChainDepStatePolyPraos`, PolyPraos.hs:551-587 (ouroboros-consensus 2416493b). The
    * new-epoch test uses the old epoch's first slot and size; it does not ask a limited forecast
    * for the epoch of the new slot (`Protocol/Ledger/Util.hs:isNewEpoch`). Slot subtraction and
    * epoch addition are Word64.
    */
  def tick(
      config: Config,
      ledger: LedgerView,
      slot: SlotNo,
      state: ChainState
  ): Either[Praos2Defect, Ticked] =
    val p = state.protocol.praos
    val info = config.epochInfo
    for
      oldEpoch <- p.lastSlot match
        case WithOrigin.Origin => Right(EpochNo.fromUnsigned(0))
        case WithOrigin.At(s)  => info.epochOf(s)
      size <- info.epochSize(oldEpoch)
      _ <- Either.cond(!size.isZero, (), Praos2Defect.ZeroEpochSize(oldEpoch))
      first <- info.firstSlot(oldEpoch)
      elapsed = Word64.fromUnsigned((slot.toBigInt - first.toBigInt).toLong).toBigInt
      next = EpochNo.fromUnsigned((oldEpoch.toBigInt + elapsed / size.toBigInt).toLong)
      protocol =
        if next.toBigInt > oldEpoch.toBigInt then State.newEpoch(state.protocol)
        else state.protocol
    yield Ticked(state.copy(protocol = protocol), ledger)

  /** Full ChainSync header validation: block number, slot, previous hash, checkpoint, envelope,
    * then protocol (`HeaderValidation.hs:374-386,518-526`, ouroboros-consensus 2416493b).
    */
  def validate(config: Config, header: LeiosHeader, ticked: Ticked): Either[Failure, ChainState] =
    // the protocol checks run only once the envelope holds, as `validateHeader` runs them
    envelope(config, header, ticked).flatMap(_ => validateProtocol(config, header, ticked))

  /** The protocol portion used for an announced header that need not extend the local tip
    * (`HeaderValidation.hs:536-550`, ouroboros-consensus 2416493b). Its caller still supplies the
    * appropriate ticked forecast.
    */
  def validateProtocol(
      config: Config,
      header: LeiosHeader,
      ticked: Ticked
  ): Either[Failure, ChainState] =
    val p = ticked.chain.protocol.praos
    for
      slot <- SlotNo.fromBigInt(header.slot).leftMap(Praos2Defect.Vocabulary(_))
      blockNo <- BlockNo.fromBigInt(header.blockNo).leftMap(Praos2Defect.Vocabulary(_))
      _ <- leiosChecks(config.epochInfo, ticked.ledger, slot, header, ticked.chain.protocol)
      issuer <- Praos.issuerOf(header.issuerHash).leftMap(Praos2Defect.Vocabulary(_))
      pool <- KeyHash.fromBytes[StakePool](issuer.bytes).leftMap(Praos2Defect.Vocabulary(_))
      sequence <- Praos.counterOf(header.opCert.sequence).leftMap(Praos2Defect.Vocabulary(_))
      _ <- certificate(
        config.praos,
        ticked.ledger.pools.contains(pool),
        ticked.chain.protocol,
        issuer,
        sequence,
        header
      )
      _ <- election(config, ticked.ledger, p, pool, header)
      next <- reupdate(config, header, ticked)
    yield ChainState(Some(Tip(header.hash, blockNo, slot)), next)

  /** `validateAnnouncementChainDepState` of the Leios build (`Shelley/Ledger/Leios.hs:286-321`,
    * ouroboros-consensus 2416493b): the relaxed, out-of-context protocol checks of a header relayed
    * as an announcement, against the immutable tip's state ticked to its slot. Only the Leios
    * checks that need no predecessor run (`leiosContextFreeHeaderChecks`, `PolyPraos.hs:692-711`:
    * the announcement's size), then the election proof (`doValidateVRFSignature`, `:810-839`), then
    * the signatures and the counter (`doValidateKESSignatureWorker DoNotUpperBoundOCERT`,
    * `:879-920`): a counter above the recorded one is honest lag, so it has no upper bound, and a
    * counter below it, or none recorded, is [[OcinStaleness.Stale]] where full validation refuses.
    * No state is produced: the announcement is not applied.
    *
    * Whether the chain shows a reused certificate is not asked here: that is a question of the
    * header's own ancestors, not of the immutable tip ([[reuseAfter]]).
    */
  def validateAnnouncement(
      config: Config,
      header: LeiosHeader,
      ticked: Ticked
  ): Either[Failure, OcinStaleness] =
    val p = ticked.chain.protocol.praos
    for
      _ <- announcementSize(ticked.ledger, header)
      issuer <- Praos.issuerOf(header.issuerHash).leftMap(Praos2Defect.Vocabulary(_))
      pool <- KeyHash.fromBytes[StakePool](issuer.bytes).leftMap(Praos2Defect.Vocabulary(_))
      _ <- election(config, ticked.ledger, p, pool, header)
      sequence <- Praos.counterOf(header.opCert.sequence).leftMap(Praos2Defect.Vocabulary(_))
      _ <- signatures(config.praos, header)
    yield recorded(ticked.ledger.pools.contains(pool), p, issuer) match
      case Some(previous) if previous.toBigInt <= sequence.toBigInt => OcinStaleness.Fresh
      case Some(_) | None                                           => OcinStaleness.Stale

  /** Whether the chain shows the certificate of `header` where `parent` is the state after the
    * block the header names as its predecessor ([[reuse]]): the question Dingo's prototype asks of
    * an announcing header as of any other, by a walk from that predecessor (`opCertReuseLookupFor`,
    * dingo 615343434b `ledger/opcert_reuse.go:241-264`), which the immutable tip's state cannot
    * answer for a pool that made a block since.
    */
  def reuseAfter(parent: State, header: LeiosHeader): Either[Praos2Defect, Reuse] =
    reuseAfter(parent, header.issuerHash, header.opCert)

  /** [[reuseAfter]] of a header of the pool `pool`, a key hash, with the certificate `cert`: what a
    * forger asks before it writes the header, as Dingo's forger asks its chain by the same walk
    * (`OpCertIntroducedOnChain`, dingo 615343434b `ledger/opcert_reuse.go:212-225`).
    */
  def reuseAfter(parent: State, pool: Bytes, cert: Header.OpCert): Either[Praos2Defect, Reuse] =
    for
      issuer <- Praos.issuerOf(pool).leftMap(Praos2Defect.Vocabulary(_))
      sequence <- Praos.counterOf(cert.sequence).leftMap(Praos2Defect.Vocabulary(_))
      shown <- reuse(parent, issuer, sequence, cert)
    yield shown

  /** A reused certificate the chain does not show, as full validation refuses it. */
  def notShown(header: LeiosHeader): Praos2Error =
    Praos2Error.Certificate(OCertError.ReusedNotIntroduced(header.issuerHash))

  /** `additionalEnvelopeChecks` of a Shelley-based block (`Shelley/Ledger/Ledger.hs`, ouroboros-
    * consensus 2416493b), the envelope checks a relayed announcement's header meets out of context
    * (`validateAnnouncementHeader`, `LeiosDemoLogic/Announcements/Validate.hs:218-224`): the node's
    * major version, the header's size and the body's size in `view`. The header's size is
    * `pHeaderSize = LeiosCodec.headerSize` ([[LeiosHeader.size]], whose bytes are the format's one
    * place), not the length of the bytes it came in (`envelopeChecks` of `Praos2`,
    * ouroboros-consensus e22007791 `Shelley/Protocol/Praos.hs:232-237`).
    */
  def additionalEnvelope(
      config: Config,
      header: LeiosHeader,
      view: LedgerView
  ): Either[EnvelopeError, Unit] =
    for
      _ <- Either.cond(
        view.protocolVersion.major.toBigInt <= config.maxMajor.toBigInt,
        (),
        EnvelopeError.ObsoleteNode(view.protocolVersion.major.toBigInt, config.maxMajor.toBigInt)
      )
      _ <- Either.cond(
        header.size <= view.maxHeaderSize.toInt,
        (),
        EnvelopeError.HeaderSizeTooLarge(header.size, view.maxHeaderSize.toInt)
      )
      _ <- Either.cond(
        header.bodySize <= view.maxBodySize.toLong,
        (),
        EnvelopeError.BlockSizeTooLarge(header.bodySize, view.maxBodySize.toLong)
      )
    yield ()

  /** `doValidateVRFSignature` (`PolyPraos.hs:810-839`, ouroboros-consensus 2416493b): the issuer's
    * stake and VRF key, then the proof and the leader threshold.
    */
  private def election(
      config: Config,
      ledger: LedgerView,
      p: PraosState,
      pool: KeyHash[StakePool],
      header: LeiosHeader
  ): Either[Failure, Unit] =
    for
      registered <- ledger.pools
        .get(pool)
        .toRight[Failure](Praos2Error.Praos(PraosError.IssuerWithoutStake(pool.bytes)))
      vrfHash = Blake2b.hash256.hash(header.vrfVkey)
      _ <- Either.cond[Failure, Unit](
        vrfHash == registered.vrf.bytes,
        (),
        Praos2Error.Praos(PraosError.VrfKeyMismatch(pool.bytes, vrfHash, Set(registered.vrf.bytes)))
      )
      _ <- Praos
        .verifyVrfWithStake(
          header.asPraosHeader,
          p.epochNonce,
          config.praos,
          Some(Right(PraosLeaderThreshold.Fraction.storedStake(registered.share)))
        )
        .leftMap[Failure] {
          case e: PraosError     => Praos2Error.Praos(e)
          case d: ProviderDefect => d
        }
    yield ()

  /** Reapply an already validated header, as `reupdateChainDepStatePolyPraos` does. The caller owns
    * that precondition; this path consumes the certified output without verifying its proof.
    */
  def reupdate(config: Config, header: LeiosHeader, ticked: Ticked): Either[Praos2Defect, State] =
    val p = ticked.chain.protocol.praos
    for
      slot <- SlotNo.fromBigInt(header.slot).leftMap(Praos2Defect.Vocabulary(_))
      issuer <- Praos.issuerOf(header.issuerHash).leftMap(Praos2Defect.Vocabulary(_))
      sequence <- Praos.counterOf(header.opCert.sequence).leftMap(Praos2Defect.Vocabulary(_))
      epoch <- config.epochInfo.epochOf(slot)
      nextEpoch = EpochNo.fromUnsigned((epoch.toBigInt + 1).toLong)
      firstNext <- config.epochInfo.firstSlot(nextEpoch)
      evolving = p.evolvingNonce.combine(Praos.nonceValue(header.vrf.output))
      dijkstraWindow = EraConsensusConfig
        .dijkstra(using ReferenceBuild.Leios)
        .candidateNonceWindow(config.praos.geometry)
      windowEnd = SlotNo.fromUnsigned(
        (slot.toBigInt + dijkstraWindow.windowValue.toBigInt).toLong
      )
      next = p.copy(
        lastSlot = WithOrigin.At(slot),
        evolvingNonce = evolving,
        candidateNonce =
          if windowEnd.toBigInt < firstNext.toBigInt then evolving else p.candidateNonce,
        labNonce = header.prevHash.fold(Nonce.Neutral)(Nonce.Hash(_)),
        ocertCounters = p.ocertCounters.updated(issuer, sequence)
      )
      lastOpCerts <- recordedCert(ticked.chain.protocol.lastOpCerts, issuer, header.opCert)
    yield State(
      next,
      Certifiable.afterHeader(header.leios.announcement.map(AnnouncedBy(issuer, _))),
      lastOpCerts
    )

  /** The last certificates after a block of `issuer` with `cert`: only a header in the reuse form
    * records its certificate ([[LastOpCert]]).
    */
  private[consensus] def recordedCert(
      last: LastOpCerts,
      issuer: KeyHash[BlockIssuer],
      cert: Header.OpCert
  ): Either[Praos2Defect, LastOpCerts] =
    cert.auth match
      case Header.OpCert.Auth.Signed(_) => Right(last)
      case Header.OpCert.Auth.Introduced(_, _) | Header.OpCert.Auth.Reused =>
        lastOpCert(cert).map(last.updated(issuer, _))

  private def lastOpCert(cert: Header.OpCert): Either[Praos2Defect, LastOpCert] =
    (
      Hash32.fromBytes(cert.hotVkey),
      Word64.fromBigInt(VocabError.Kind.KesPeriod, cert.kesPeriod)
    ).mapN(LastOpCert(_, _)).leftMap(Praos2Defect.Vocabulary(_))

  /** Whether the chain shows the cold key's consent to the certificate of a header. */
  enum Reuse:
    case Shown, NotShown

  /** The rule of operational certificate reuse of Dingo's post-quantum prototype (`introduced`,
    * dingo 615343434b `ledger/opcert_reuse.go:29-44, 127-158`; asked by `VerifyBlock`, gouroboros
    * 21e6ecb575 `ledger/verify_block.go:1333-1356`): a header that reuses a certificate is valid
    * only if the nearest block of the same pool among its ancestors carries exactly that
    * certificate, hot key, counter and start period. That walk over the ancestors is here the
    * state's last certificate of the pool, which every block of the pool in the reuse form replaces
    * ([[reupdate]]), with the counter of [[PraosState.ocertCounters]]. The walk gives up below the
    * first slot of the certificate's start period; no block there carries the certificate, since a
    * header is refused before its certificate's start ([[Praos2Error.KesBeforeStart]]), so the two
    * agree. A header in another form shows the consent itself ([[OCertRules.verifyPostQuantum]]).
    */
  private[consensus] def reuse(
      state: State,
      issuer: KeyHash[BlockIssuer],
      sequence: Word64,
      cert: Header.OpCert
  ): Either[Praos2Defect, Reuse] =
    cert.auth match
      case Header.OpCert.Auth.Signed(_) | Header.OpCert.Auth.Introduced(_, _) => Right(Reuse.Shown)
      case Header.OpCert.Auth.Reused =>
        lastOpCert(cert).map { certificate =>
          val same = state.lastOpCerts.get(issuer).contains(certificate) &&
            state.praos.ocertCounters.get(issuer).contains(sequence)
          if same then Reuse.Shown else Reuse.NotShown
        }

  private def envelope(config: Config, header: LeiosHeader, ticked: Ticked): Either[Failure, Unit] =
    for
      expectedNo <- ticked.chain.tip match
        case None => Right(BlockNo.fromUnsigned(0))
        case Some(t) =>
          t.blockNo.word.successor
            .map(w => BlockNo.fromUnsigned(w.bits))
            .toRight[Failure](Praos2Defect.SuccessorOverflow(VocabError.Kind.BlockNo))
      _ <- Either.cond[Failure, Unit](
        header.blockNo == expectedNo.toBigInt,
        (),
        Praos2Error.UnexpectedBlockNo(expectedNo, header.blockNo)
      )
      expectedSlot <- ticked.chain.tip match
        case None => Right(SlotNo.fromUnsigned(0))
        case Some(t) =>
          t.slot.word.successor
            .map(w => SlotNo.fromUnsigned(w.bits))
            .toRight[Failure](Praos2Defect.SuccessorOverflow(VocabError.Kind.SlotNo))
      _ <- Either.cond(
        header.slot >= expectedSlot.toBigInt,
        (),
        Praos2Error.UnexpectedSlotNo(expectedSlot, header.slot)
      )
      previous = ticked.chain.tip.map(_.hash)
      _ <- Either.cond(
        header.prevHash == previous,
        (),
        Praos2Error.UnexpectedPrevHash(previous, header.prevHash)
      )
      _ <- config.praos.checkpoints.validate(header.praosView).leftMap(Praos2Error.Envelope(_))
      _ <- additionalEnvelope(config, header, ticked.ledger).leftMap(Praos2Error.Envelope(_))
    yield ()

  /** `minCertificationSlot`, Leios/Types.hs:299-317 (ouroboros-consensus 2416493b). The caller
    * passes the current header slot's forecast length, truncated to whole milliseconds as
    * `slotLengthToMillisec` does.
    */
  def minCertificationSlot(
      slotMillis: BigInt,
      ledger: LedgerView,
      announcingSlot: SlotNo
  ): Either[Praos2Defect, SlotNo] =
    certificationGap(
      slotMillis,
      ledger.announcementPeriodMillis.toLong,
      ledger.votePeriodMillis.toLong,
      ledger.diffusionPeriodMillis.toLong
    ).map(gap => SlotNo.fromUnsigned((announcingSlot.toBigInt + gap).toLong))

  /** `certificationGapOfPeriods` (`LeiosDemoTypes.hs:2843-2853`, ouroboros-consensus 2416493b), the
    * `L` of CIP-164: the slots between an endorser block's announcement and the earliest block that
    * may certify it, `3 * announcement + vote + diffusion` milliseconds over the slot length,
    * rounded up, since a partly elapsed slot has not elapsed. A slot length of no millisecond is
    * the reference's `error`.
    */
  def certificationGap(
      slotMillis: BigInt,
      announcementMillis: BigInt,
      voteMillis: BigInt,
      diffusionMillis: BigInt
  ): Either[Praos2Defect, BigInt] =
    if slotMillis <= 0 then Left(Praos2Defect.NonPositiveSlotLength(slotMillis))
    else
      val total = BigInt(3) * announcementMillis + voteMillis + diffusionMillis
      Right((total + slotMillis - 1) / slotMillis)

  private def leiosChecks(
      info: EpochInfo,
      ledger: LedgerView,
      slot: SlotNo,
      header: LeiosHeader,
      state: State
  ): Either[Praos2Error | Praos2Defect, Unit] =
    for
      _ <- announcementSize(ledger, header)
      _ <-
        if !header.leios.blockBodyContainsLeiosCert then Right(())
        else
          // `certifiablePolyPraos` (PolyPraos.hs:901-935, e22007791db8); a state at origin has
          // applied no header, the same situation as announcing nothing
          (state.certifiable, state.praos.lastSlot) match
            case (Certifiable.Announced(_), WithOrigin.At(announcingSlot)) =>
              for
                millis <- info.slotLengthMillis(slot)
                earliest <- minCertificationSlot(millis, ledger, announcingSlot)
                _ <- Either.cond[Praos2Error | Praos2Defect, Unit](
                  slot.toBigInt >= earliest.toBigInt,
                  (),
                  Praos2Error.LeiosCertTooYoung(announcingSlot, slot, earliest)
                )
              yield ()
            case (Certifiable.NotCertifiable(why), lastSlot) =>
              Left(Praos2Error.LeiosCertWithoutAnnouncement(why, lastSlot, slot))
            case (Certifiable.Announced(_), WithOrigin.Origin) =>
              Left(
                Praos2Error.LeiosCertWithoutAnnouncement(
                  WhyNotCertifiable.NothingAnnounced,
                  WithOrigin.Origin,
                  slot
                )
              )
    yield ()

  /** `leiosContextFreeHeaderChecks` (`PolyPraos.hs:692-711`, ouroboros-consensus 2416493b): the
    * announced endorser block's size within the view's bound.
    */
  private def announcementSize(
      ledger: LedgerView,
      header: LeiosHeader
  ): Either[Praos2Error, Unit] =
    header.leios.announcement.traverse_ { a =>
      Either.cond(
        a.size <= ledger.maxEbReferencesSize.toLong,
        (),
        Praos2Error.LeiosEbTooBig(a.size, ledger.maxEbReferencesSize)
      )
    }

  /** The certificate checks precede the VRF checks (PolyPraos.hs:615-624,900-937,
    * ouroboros-consensus 2416493b). The reference adds KES periods and increments certificate
    * counters in unsigned machine words.
    */
  private def certificate(
      config: PraosConfig,
      knownPool: Boolean,
      chain: State,
      issuer: KeyHash[BlockIssuer],
      sequence: Word64,
      header: LeiosHeader
  ): Either[Failure, Unit] =
    val state = chain.praos
    for
      _ <- signatures(config, header)
      _ <- reuse(chain, issuer, sequence, header.opCert).flatMap[Failure, Unit] {
        case Reuse.Shown => Right(())
        case Reuse.NotShown =>
          Left(Praos2Error.Certificate(OCertError.ReusedNotIntroduced(issuer.bytes)))
      }
      previous <- recorded(knownPool, state, issuer)
        .toRight(Praos2Error.Certificate(OCertError.NoCounter(issuer.bytes)))
      _ <- counterFollows(previous, sequence)
    yield ()

  /** The counter `sequence` after the recorded `previous`: the same or the next, the next in
    * unsigned machine words (`doValidateKESSignatureWorker`, `PolyPraos.hs:929-937`,
    * ouroboros-consensus 2416493b).
    */
  private def counterFollows(previous: Word64, sequence: Word64): Either[Praos2Error, Unit] =
    val upper = Word64.fromUnsigned(previous.bits + 1)
    for
      _ <- Either.cond(
        previous.toBigInt <= sequence.toBigInt,
        (),
        Praos2Error.CounterTooSmall(previous, sequence)
      )
      _ <- Either.cond(
        sequence.toBigInt <= upper.toBigInt,
        (),
        Praos2Error.CounterOverIncremented(previous, sequence)
      )
    yield ()

  /** The counter rule of a header of the pool `pool`, a key hash, with the certificate `cert`, on
    * the state `parent` the block it extends left: what [[validate]] would say of the counter of a
    * block of a pool of the stake distribution, asked before the block is built, as the forge loop
    * of Dingo's prototype asks it of a slot it leads and declines the slot
    * (`validateOpCertSequence`, dingo 615343434b `ledger/forging/keys.go:2044-2063`, the rule
    * `ledger/eras/opcert.go:39-63`).
    */
  def counterAfter(
      parent: State,
      pool: Bytes,
      cert: Header.OpCert
  ): Either[Praos2Defect | Praos2Error, Unit] =
    type Refusal = Praos2Defect | Praos2Error
    def named[A](read: Either[xyz.kd5ujc.scarab.ledger.state.VocabError, A]): Either[Refusal, A] =
      read.leftMap(Praos2Defect.Vocabulary(_))
    for
      issuer <- named(Praos.issuerOf(pool))
      sequence <- named(Praos.counterOf(cert.sequence))
      previous = recorded(knownPool = true, parent.praos, issuer).getOrElse(Word64.zero)
      _ <- counterFollows(previous, sequence).leftWiden[Refusal]
    yield ()

  /** `currentIssueNo` of `doValidateKESSignatureWorker` (`PolyPraos.hs:921-928`,
    * ouroboros-consensus 2416493b): the counter recorded for the issuer, or 0 for a pool of the
    * stake distribution without one.
    */
  private def recorded(
      knownPool: Boolean,
      state: PraosState,
      issuer: KeyHash[BlockIssuer]
  ): Option[Word64] =
    state.ocertCounters.get(issuer).orElse(Option.when(knownPool)(Word64.zero))

  /** The KES period's bounds and the two signatures, the counter's checks aside
    * (`doValidateKESSignatureWorker`, `PolyPraos.hs:893-905`, ouroboros-consensus 2416493b).
    */
  private def signatures(config: PraosConfig, header: LeiosHeader): Either[Failure, Unit] =
    val start = header.opCert.kesPeriod
    for
      _ <- Either.cond(
        config.slotsPerKesPeriod > 0,
        (),
        Praos2Defect.NonPositiveKesPeriod(config.slotsPerKesPeriod)
      )
      current = header.slot / config.slotsPerKesPeriod
      _ <- Either.cond(start <= current, (), Praos2Error.KesBeforeStart(start, current))
      end = Word64.fromUnsigned((start + config.maxKesEvolutions).toLong).toBigInt
      _ <- Either.cond(
        current < end,
        (),
        Praos2Error.KesAfterEnd(current, start, config.maxKesEvolutions)
      )
      _ <- config.verdicts
        .opCert(header.praosView, config.slotsPerKesPeriod, config.maxKesEvolutions)
        .refusedAs(Praos2Error.Certificate(_))
    yield ()
