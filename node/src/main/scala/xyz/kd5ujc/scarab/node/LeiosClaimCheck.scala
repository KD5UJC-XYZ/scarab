// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.LeiosView
import cats.Monad
import cats.effect.Ref
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncementFields, LeiosValidClaims, TipCommittee}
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

/** The claim recording of the certificate precheck (`precheckLeiosCert`, ouroboros-consensus
  * 2416493b `Storage/ChainDB/Impl/ChainSel.hs:762-835`), run on a block added to the received log
  * before chain selection reaches it, as `chainSelAddBlock` runs it after `putBlock` (`:484-506`).
  *
  * A certifying block's claim is decided ([[LeiosValidClaims.decide]]) against its predecessor, the
  * announcing block, with the committee of that block's slot, which the predecessor the block was
  * added with gives ([[BlockPool.Predecessor]]): the view the predecessor's header was validated
  * against (`getLeiosCommitteeFromView`), or for a block forged here the state of the block it
  * extends. An established claim is recorded with what the announcing block announced, as the
  * received log's index has it (`getBlockInfo`), which the `leiosFocus` thread ([[LeiosFocus]])
  * turns into an endorser block to fetch.
  *
  * A rejected claim makes the block invalid, as `checkLeiosCert` makes it at ouroboros-consensus
  * d6856cd1 (`Storage/ChainDB/Impl/ChainSel.hs:518-540, 1503-1545`): its refusal ([[refusal]]) is
  * recorded and its sender blamed by the selection worker, which runs no chain selection for it. A
  * certificate whose claim is not held when its block is applied (one this check did not decide,
  * for an unknown predecessor or a committee or backend defect; a forged block's; one of a block
  * the start applies again) is judged again before the endorser block is applied ([[backstop]]).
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

  /** What a recording did, for the trace. */
  enum Outcome derives CanEqual:
    /** The block carries no certificate. */
    case NotCertifying

    /** What the block was added with does not give its predecessor's committee: a block whose
      * predecessor's view is not known ([[BlockPool.Predecessor.Unknown]]), or one forged on a
      * block no longer on the selection.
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
          case LeiosValidClaims.Rejection.AfterGenesis => ("rejected", "AfterGenesis")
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

  /** The check of a block `header` with body `raw`, added with `predecessor`, as it arrives: its
    * precheck's outcome (`outcome`, [[precheck]]) traced (`traced`), a recorded claim as
    * [[log.NodeEvent.LeiosValidClaim]] and any other outcome of a certifying block as
    * [[log.NodeEvent.LeiosClaimNotRecorded]], and the block's invalidity, if the claim is rejected
    * ([[refusal]]): what the selection worker refuses the block with
    * ([[BlockSelection.Before.delivered]], `checkLeiosCert` at ouroboros-consensus d6856cd1,
    * `Storage/ChainDB/Impl/ChainSel.hs:518-540`).
    */
  def arrival[F[_]: Monad](
      outcome: (Header, Bytes, BlockPool.Predecessor) => F[Outcome],
      traced: log.NodeEvent => F[Unit]
  )(header: Header, raw: Bytes, predecessor: BlockPool.Predecessor): F[Option[ValidationError]] =
    outcome(header, raw, predecessor)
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

  /** The precheck of a block `header` with body `raw`, added with `predecessor`: its certificate,
    * if it carries one, [[recorded]].
    *
    * @param committee
    *   the committee of a state of the selection (the rules' `committeeOf`)
    * @param seated
    *   the committee of a view's seated committee and quorum (the rules' `seated`)
    * @param announced
    *   what a held block announced, as the received log's index has it, none for a block it does
    *   not hold or holds forgotten
    */
  def precheck[F[_]: Monad, S](
      claims: Ref[F, LeiosValidClaims],
      chain: F[VolatileChain[S]],
      committee: S => F[Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]],
      seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]],
      announced: F[Bytes => Option[AnnouncementFields]]
  )(header: Header, raw: Bytes, predecessor: BlockPool.Predecessor): F[Outcome] =
    certificate(header, raw).fold(Outcome.NotCertifying.pure[F])(
      recorded(claims, chain, committee, seated, announced)(_, header.prevHash, predecessor)
    )

  /** The claim of a block certifying with `cert`, whose predecessor is `previous`, decided against
    * the announcing block `announcingOf` makes of them, and recorded in `claims` if established. A
    * recorded claim is not checked again, nor its committee asked for (`decideClaim`).
    */
  def recorded[F[_]: Monad, S](
      claims: Ref[F, LeiosValidClaims],
      chain: F[VolatileChain[S]],
      committee: S => F[Option[Either[LeiosCertificationDefect, Option[TipCommittee]]]],
      seated: (LeiosCommittee, Rational) => F[Either[LeiosCertificationDefect, TipCommittee]],
      announced: F[Bytes => Option[AnnouncementFields]]
  )(cert: Certificate, previous: Option[Bytes], predecessor: BlockPool.Predecessor): F[Outcome] =
    def decided(announcing: LeiosValidClaims.Announcing): F[Outcome] =
      claims.get.flatMap(held =>
        LeiosValidClaims.decide(held, announcing, cert) match
          case Left(native) => Outcome.Undecided(Right(native.cause)).pure[F]
          case Right(LeiosValidClaims.Verdict.Established(at, rb)) =>
            // what the announcing block announced, none if the log no longer holds it
            announced.flatMap(fields =>
              claims
                .updateAndGet(_.inserted(at, previous.flatMap(fields), rb))
                .map(now => Outcome.Recorded(at, rb, now.size))
            )
          case Right(other) => Outcome.Decided(other).pure[F]
      )
    // the committee of the announcing block's slot, asked for only where its claim is not held
    def block(slot: Word64, rb: RbHash)(
        seat: => F[Either[Outcome, Option[TipCommittee]]]
    ): F[Outcome] =
      claims.get.flatMap(held =>
        if held.contains(rb) then
          Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished).pure[F]
        else
          seat.flatMap(
            _.fold(_.pure[F], c => decided(LeiosValidClaims.Announcing.Block(slot, rb, c)))
          )
      )
    def undecided(defect: LeiosCertificationDefect): Outcome = Outcome.Undecided(Left(defect))
    def announcing(hash: Option[RbHash], named: BlockPool.Predecessor): F[Outcome] =
      (hash, named) match
        case (None, _) | (_, BlockPool.Predecessor.Unknown) => Outcome.PredecessorUnknown.pure[F]
        case (_, BlockPool.Predecessor.NoPredecessor) =>
          decided(LeiosValidClaims.Announcing.AtGenesis)
        case (Some(rb), BlockPool.Predecessor.Validated(slot, view)) =>
          block(Word64.clamped(slot), rb)(view match
            case LeiosView.Of(_, seats, quorum) =>
              seats.committee.fold(
                e => Left(undecided(LeiosCertificationDefect.Seating(e))).pure[F],
                seated(_, quorum).map(_.bimap(undecided, Some(_)))
              )
            // a view of an era without Leios seats no committee (`getLeiosCommitteeFromView`)
            case LeiosView.WithoutLeios => Right(None).pure[F]
            case LeiosView.Unknown      => Left(Outcome.PredecessorUnknown).pure[F])
        case (Some(rb), BlockPool.Predecessor.Selected) =>
          chain.flatMap(c =>
            previous.flatMap(onSelection(c, _)) match
              case None => Outcome.PredecessorUnknown.pure[F]
              case Some((slot, _, state)) =>
                block(slot, rb)(committee(state).map {
                  case Some(Left(defect)) => Left(undecided(defect))
                  case found              => Right(found.flatMap(_.toOption.flatten))
                })
          )
    // `announcingOf`: a block on genesis certifies at genesis
    (previous, predecessor) match
      case (None, _) | (_, BlockPool.Predecessor.NoPredecessor) =>
        decided(LeiosValidClaims.Announcing.AtGenesis)
      case (Some(hash), named) => announcing(RbHash.fromBytes(hash), named)
