// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.{BlockRef, HeaderRules, VolatileChain}
import xyz.kd5ujc.scarab.consensus.leios.{
  CertRb,
  CertRbInfo,
  LeiosClaim,
  LeiosValidClaims,
  LeiosView,
  TipCommittee
}
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, RbHash}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  Header,
  LeiosCertRejection,
  LeiosCertificationDefect,
  ValidationError
}
import xyz.kd5ujc.scarab.ledger.state.LeiosCommittee
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The certificate check of a block as it is added (`checkLeiosCert`, ouroboros-consensus ee9649b0
  * `Storage/ChainDB/Impl/ChainSel.hs` 1515-1558), run on a block added to the received log before
  * chain selection reaches it, as `chainSelSync` runs it (`ChainSel.hs` 527-546).
  *
  * The block is checked with what validating its header revealed ([[CertRb]], `CertRbInfo`): its
  * predecessor's slot, the announcement it certifies and the Leios view at its slot, whose
  * committee must have signed the certificate. A fetched block has it from the header it was
  * matched against ([[BlockPool.Matched]]), which keeps it however the session's header history
  * moves after; a block forged here from the block it extends on the selection ([[forged]]), as the
  * forge does. A claim not held is verified, inserted and, if new, queued with that announcement in
  * one step ([[LeiosClaims.established]]), which the Recovery Path ([[LeiosFocus]]) turns into an
  * endorser block to fetch.
  *
  * A rejected claim makes the block invalid: its refusal ([[refusal]]) is recorded and its sender
  * blamed by the selection worker, which runs no chain selection for it. A certificate whose claim
  * is not held when its block is applied (one this check did not decide, a block of which nothing
  * was revealed, or a committee or backend defect; one of a block the start applies again) is
  * judged again before the endorser block is applied ([[backstop]]).
  */
object LeiosClaimCheck:
  /** The announcing block of a block whose predecessor is `previous`, when it is on `chain`, its
    * anchor (the immutable tip, whose state the chain keeps) included: its slot, hash and state.
    * None at genesis or for a predecessor off the selection.
    */
  def onSelection[S](chain: VolatileChain[S], previous: Bytes): Option[(Word64, RbHash, S)] =
    val anchor = chain.anchor.block.map(_ -> chain.anchor.state)
    (anchor.toVector ++ chain.blocks)
      .findLast(_._1.hash == previous)
      .flatMap((ref, state) =>
        RbHash.fromBytes(ref.hash).map(rb => (Word64.clamped(ref.slot), rb, state))
      )

  /** The certificate of a Dijkstra block whose header says its body carries one, decoded from its
    * body; none otherwise, and none where the body does not decode (block fetch has checked it, and
    * chain selection reports what the rules make of it).
    */
  def certificate(header: Header, raw: Bytes): Option[Certificate] =
    LeiosChainSync
      .leiosHeader(header)
      .filter(_.leios.blockBodyContainsLeiosCert)
      .flatMap(_ => FetchedBlockIntegrity.check(header, raw).toOption)
      .flatMap {
        case b: Block.Dijkstra                 => b.block.leiosCertificate.map(_.certificate)
        case _: Block.Shelley | _: Block.Byron => None
      }

  /** What checking the certificate of `header`, forged here, takes (`certRbInfo` after
    * `validateHeader`, `NodeKernel/Forge.hs` 404-421 at ouroboros-consensus ee9649b0): of the block
    * it extends, found on `chain` with its state, the slot and the header state (`at`, the unticked
    * `preparedHeaderState`), and the Leios view at the forged slot, which validating the header on
    * that state gives. Nothing is revealed where the predecessor is not on `chain` (the selection
    * has moved on since the block was forged) or its header does not validate there.
    */
  def forged[S](rules: HeaderRules[S, NodeHeaderState])(
      chain: VolatileChain[S],
      header: Header
  ): CertRb =
    val extended: Option[(Option[BlockRef], S)] = header.prevHash match
      case Some(previous) =>
        val anchor = chain.anchor.block.map(_ -> chain.anchor.state)
        (anchor.toVector ++ chain.blocks)
          .findLast(_._1.hash == previous)
          .map((ref, state) => Some(ref) -> state)
      case None => Option.when(chain.anchor.block.isEmpty)(None -> chain.anchor.state)
    extended.fold(CertRb.Unrevealed) { (tip, state) =>
      val before = rules.at(state)
      rules.validate(state, tip, before, header) match
        case HeaderRules.Outcome.Valid(next) =>
          val view = next match
            case NodeHeaderState.Shelley(_, _, _, _, leiosView) => leiosView
            case _: NodeHeaderState.Byron                       => LeiosView.WithoutLeios
          NodeHeaderRules.certRbInfo(header, tip.map(_.slot), view, before)
        case HeaderRules.Outcome.Invalid(_) | HeaderRules.Outcome.Unverifiable(_) |
            HeaderRules.Outcome.Later(_) | HeaderRules.Outcome.Undecided(_) =>
          CertRb.Unrevealed
    }

  /** What a recording did, for the trace. */
  enum Outcome derives CanEqual:
    /** The block carries no certificate. */
    case NotCertifying

    /** Nothing was revealed of what checking the certificate takes ([[CertRb.Unrevealed]]): a block
      * the start holds, one whose slot's view the node could not make, or one forged on a block no
      * longer on the selection.
      */
    case PredecessorUnknown

    /** The claim is established and recorded, the claims numbering `size`. */
    case Recorded(announcing: Word64, announcingHash: RbHash, size: Int)

    /** A verdict that records nothing: the claim was recorded already, or is not established. */
    case Decided(verdict: LeiosValidClaims.Verdict)

    /** The committee or the BLS backend failed: no verdict, nothing recorded. */
    case Undecided(defect: Either[LeiosCertificationDefect, Throwable])

  /** An outcome that records no claim, for the trace ([[log.NodeEvent.LeiosClaimNotRecorded]]). */
  type Unrecorded = Outcome.PredecessorUnknown.type | Outcome.Decided | Outcome.Undecided

  object Unrecorded:
    /** The outcome of a certifying block that records nothing, none for one that records its claim
      * or carries no certificate.
      */
    def of(outcome: Outcome): Option[Unrecorded] = outcome match
      case Outcome.NotCertifying | Outcome.Recorded(_, _, _) => None
      case Outcome.PredecessorUnknown                        => Some(Outcome.PredecessorUnknown)
      case d: Outcome.Decided                                => Some(d)
      case u: Outcome.Undecided                              => Some(u)

    /** The trace's `outcome` and `detail`: what was decided, and of what. */
    def rendered(outcome: Unrecorded): (String, String) = outcome match
      case Outcome.PredecessorUnknown => ("predecessorUnknown", "")
      case Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished) =>
        ("alreadyEstablished", "")
      case Outcome.Decided(LeiosValidClaims.Verdict.Established(at, rb)) =>
        ("established", s"${at.toBigInt} ${rb.bytes.hex}")
      case Outcome.Decided(LeiosValidClaims.Verdict.Rejected(rejection)) =>
        rejection match
          case LeiosValidClaims.Rejection.AfterGenesis       => ("rejected", "AfterGenesis")
          case LeiosValidClaims.Rejection.NothingCertifiable => ("rejected", "NothingCertifiable")
          case LeiosValidClaims.Rejection.MissingCommittee(rb) =>
            ("rejected", s"MissingCommittee ${rb.bytes.hex}")
          case LeiosValidClaims.Rejection.InvalidCertificate(rb, error) =>
            ("rejected", s"InvalidCertificate ${rb.bytes.hex} $error")
      case Outcome.Undecided(defect) =>
        ("undecided", defect.fold(_.toString, e => s"${e.getClass.getName}: ${e.getMessage}"))

  /** The invalidity of the block at `point` whose precheck had `outcome`: a rejected claim makes
    * the block invalid (`ExtValidationErrorLeiosCert`, ouroboros-consensus d6856cd1
    * `Storage/ChainDB/Impl/ChainSel.hs:532-540`); every other outcome lets chain selection go on
    * (`:524-531`).
    */
  def refusal(point: ChainSync.Point, outcome: Outcome): Option[ValidationError] = outcome match
    case Outcome.Decided(LeiosValidClaims.Verdict.Rejected(rejection)) =>
      Some(ValidationError(point, BlockFailure.LeiosCert(rejection.certRejection)))
    case Outcome.Decided(
          LeiosValidClaims.Verdict.AlreadyEstablished | LeiosValidClaims.Verdict.Established(_, _)
        ) | Outcome.NotCertifying | Outcome.PredecessorUnknown | Outcome.Recorded(_, _, _) |
        Outcome.Undecided(_) =>
      None

  /** The check of a block `header` with body `raw`, added with `matched`, as it arrives: its
    * precheck's outcome (`outcome`, [[precheck]]) traced (`traced`), a recorded claim as
    * [[log.NodeEvent.LeiosValidClaim]] and any other outcome of a certifying block as
    * [[log.NodeEvent.LeiosClaimNotRecorded]], and the block's invalidity, if the claim is rejected
    * ([[refusal]]): what the selection worker refuses the block with
    * ([[BlockSelection.Before.delivered]], `chainSelSync` at ouroboros-consensus ee9649b0,
    * `Storage/ChainDB/Impl/ChainSel.hs` 527-546).
    */
  def arrival[F[_]: Monad](
      outcome: (Header, Bytes, BlockPool.Matched) => F[Outcome],
      traced: log.NodeEvent => F[Unit]
  )(header: Header, raw: Bytes, matched: BlockPool.Matched): F[Option[ValidationError]] =
    outcome(header, raw, matched)
      .flatTap {
        case Outcome.Recorded(at, rb, size) =>
          traced(
            log.NodeEvent.LeiosValidClaim(header.slot, header.hash, at.toBigInt, rb.bytes, size)
          )
        case other =>
          Unrecorded
            .of(other)
            .traverse_((o: Unrecorded) =>
              traced(log.NodeEvent.LeiosClaimNotRecorded(header.slot, header.hash, o))
            )
      }
      .map(refusal(header.point, _))

  /** The judgement, before its endorser block is applied, of the certificate `cert` of a block
    * whose predecessor is `previous`, at `predecessorSlot`, on the ledger state of that
    * predecessor, for a block whose claim chain selection does not hold (one the precheck could not
    * decide, or a forged block's, whose verdict is not used): the claim decided as the precheck
    * decides it ([[LeiosValidClaims.decide]], `checkLeiosCert`, ouroboros-consensus d6856cd1
    * `Storage/ChainDB/Impl/ChainSel.hs:1503-1545`), against the claims `held` and the committee of
    * the predecessor's state (`committee`, the rules' `committeeOf`), and none recorded. A block on
    * genesis certifies at genesis (`leiosClaim`, `Leios/Cert.hs:50-64`). The committee is taken
    * from the predecessor's ledger state rather than read from the view the block's header was
    * validated against (`CertRbInfo`, #1688); for a header that validated it is the same committee,
    * as a certifying header is valid only in its predecessor's epoch (Praos2's
    * `markUncertifiable`), whose committee is fixed (`Leios/Cert.hs:66-77`).
    *
    * Its rejection, if any. A claim held or established, a predecessor's hash that is not a header
    * hash, a committee defect or a failure of the BLS backend is none: the block goes on as before.
    */
  def backstop(
      held: LeiosValidClaims,
      cert: Certificate,
      previous: Option[Bytes],
      predecessorSlot: Option[Word64],
      committee: Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]
  ): Option[LeiosCertRejection] =
    val announcing: Option[LeiosValidClaims.Announcing] = (previous, predecessorSlot) match
      case (Some(hash), Some(slot)) =>
        (RbHash.fromBytes(hash), committee) match
          case (None, _) | (_, Some(Left(_))) => None
          case (Some(rb), found) =>
            Some(LeiosValidClaims.Announcing.Block(slot, rb, found.flatMap(_.toOption.flatten)))
      case (None, _) | (_, None) => Some(LeiosValidClaims.Announcing.AtGenesis)
    announcing.flatMap(a =>
      LeiosValidClaims.decide(held, a, cert) match
        case Right(LeiosValidClaims.Verdict.Rejected(rejection)) => Some(rejection.certRejection)
        case Right(LeiosValidClaims.Verdict.AlreadyEstablished) |
            Right(LeiosValidClaims.Verdict.Established(_, _)) | Left(_) =>
          None
    )

  /** The check of a block `header` with body `raw`, added with `matched`: its certificate, if it
    * carries one, [[recorded]] with what validating the header revealed, that of a block forged
    * here found by `forged` ([[LeiosClaimCheck.forged]]).
    *
    * @param seated
    *   the committee of a view's seated committee and quorum (the rules' `seated`)
    */
  def precheck[F[_]: Monad](
      claims: LeiosClaims[F],
      seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]],
      forged: Header => F[CertRb]
  )(header: Header, raw: Bytes, matched: BlockPool.Matched): F[Outcome] =
    certificate(header, raw).fold(Outcome.NotCertifying.pure[F])(cert =>
      (matched match
        case BlockPool.Matched.Validated(certRb) => certRb.pure[F]
        case BlockPool.Matched.Forged            => forged(header)
      ).flatMap(recorded(claims, seated)(cert, header.prevHash, _))
    )

  /** `checkLeiosCert` (`ChainSel.hs` 1532-1558 at ouroboros-consensus ee9649b0) of a block
    * certifying with `cert`, whose predecessor is `previous`, with what validating its header
    * revealed: none checkable rejects it ([[LeiosValidClaims.Rejection.NothingCertifiable]]); the
    * claim of its predecessor's hash and slot (`leiosClaim`) is held already, or is verified
    * against the committee the view seats (`verifyLeiosClaim`) and, if established, inserted and
    * queued with the announcement it certifies in one step. A held claim is not checked again, nor
    * its committee asked for. Nothing revealed is no verdict ([[Outcome.PredecessorUnknown]]).
    */
  def recorded[F[_]: Monad](
      claims: LeiosClaims[F],
      seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]]
  )(cert: Certificate, previous: Option[Bytes], certRb: CertRb): F[Outcome] =
    def undecided(defect: LeiosCertificationDefect): Outcome = Outcome.Undecided(Left(defect))
    def checked(info: CertRbInfo, rb: RbHash): F[Outcome] =
      val claim = LeiosClaim(info.predecessorSlot, rb)
      claims.held.flatMap(held =>
        if held.contains(claim) then
          Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished).pure[F]
        else
          info.leiosLedgerView.committee.committee
            .fold(
              e => Left(undecided(LeiosCertificationDefect.Seating(e))).pure[F],
              seated(_, info.leiosLedgerView.quorum).map(_.leftMap(undecided))
            )
            .flatMap {
              case Left(outcome) => outcome.pure[F]
              case Right(committee) =>
                LeiosValidClaims.decide(
                  held,
                  LeiosValidClaims.Announcing.Block(claim.slot, rb, Some(committee)),
                  cert
                ) match
                  case Left(native) => Outcome.Undecided(Right(native.cause)).pure[F]
                  case Right(LeiosValidClaims.Verdict.Established(at, hash)) =>
                    // none inserted: established meanwhile, or older than the slot pruned to
                    claims
                      .established(claim, info.certifiedAnnouncement)
                      .map(
                        _.fold(Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished))(now =>
                          Outcome.Recorded(at, hash, now.size)
                        )
                      )
                  case Right(other) => Outcome.Decided(other).pure[F]
            }
      )
    certRb match
      case CertRb.Unrevealed => Outcome.PredecessorUnknown.pure[F]
      case CertRb.Revealed(None) =>
        Outcome
          .Decided(
            LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.NothingCertifiable)
          )
          .pure[F]
      // `leiosClaim`: a predecessor's hash that is none certifies at genesis
      case CertRb.Revealed(Some(info)) =>
        previous.flatMap(RbHash.fromBytes) match
          case Some(rb) => checked(info, rb)
          case None =>
            previous.fold(
              Outcome
                .Decided(
                  LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.AfterGenesis)
                )
                .pure[F]
            )(_ => Outcome.PredecessorUnknown.pure[F])
