// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, Certificate, RbHash, VerificationError}
import xyz.kd5ujc.scarab.ledger.LeiosCertRejection
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What a block containing a certificate claims: that the endorser block its predecessor announced
  * is certified (`LeiosClaim`, `Leios/Cert.hs` 26-36 at ouroboros-consensus ee9649b0). The
  * predecessor's slot and hash identify the claim; claims order by slot first.
  */
final case class LeiosClaim(slot: Word64, rbHash: RbHash) derives CanEqual

object LeiosClaim:
  /** Slot first, then the hash (`deriving Ord` of `LeiosClaim`). */
  given Ordering[LeiosClaim] =
    Ordering
      .by[LeiosClaim, Word64](_.slot)(using LeiosOrders.slotOrdering)
      .orElseBy(_.rbHash)(using LeiosOrders.rbHashOrdering)

/** The blocks known to announce an endorser block that some valid certificate certifies, each with
  * its slot (`LeiosValidClaims`, `Storage/ChainDB/Impl/Leios.hs` 182-195 at ouroboros-consensus
  * ee9649b0), and the slot they were most recently pruned to, so that a claim established after the
  * pruning cannot undo it. A block making an already established claim need not have its
  * certificate verified again on arrival.
  */
final case class LeiosValidClaims private (claims: SortedSet[LeiosClaim], prunedSlot: Word64):

  /** `insertLeiosValidClaim` (`Leios.hs` 200-207): the claims with `claim` recorded, none if it is
    * established already or its announcing block is older than the slot pruned to.
    */
  def inserted(claim: LeiosClaim): Option[LeiosValidClaims] =
    if LeiosOrders.slotOrdering.lt(claim.slot, prunedSlot) || claims.contains(claim) then None
    else Some(copy(claims = claims + claim))

  /** `isLeiosValidClaim` (`Leios.hs` 209-210). */
  def contains(claim: LeiosClaim): Boolean = claims.contains(claim)

  /** `pruneLeiosValidClaims` (`Leios.hs` 212-220): every claim whose announcing block is older than
    * `slot` forgotten, and the fence kept at the newest slot ever pruned to.
    */
  def pruned(slot: Word64): LeiosValidClaims =
    LeiosValidClaims(
      claims.dropWhile(c => LeiosOrders.slotOrdering.lt(c.slot, slot)),
      LeiosOrders.slotOrdering.max(slot, prunedSlot)
    )

  /** How many claims are established, for the trace. */
  def size: Int = claims.size

object LeiosValidClaims:
  /** `emptyLeiosValidClaims` (`Leios.hs` 197-198). */
  val empty: LeiosValidClaims =
    LeiosValidClaims(SortedSet.empty[LeiosClaim], Word64.clamped(BigInt(0)))

  /** What is known of the block that announced the endorser block a certifying block certifies,
    * which is that block's predecessor: none (`leiosClaim`'s `LeiosCertAtGenesis`, `Leios/Cert.hs`
    * 50-64 at ouroboros-consensus ee9649b0), or its slot and hash, which make the claim, and the
    * committee that must have signed (`verifyLeiosClaim`'s view, `Cert.hs` 66-93).
    */
  enum Announcing:
    /** The certifying block's predecessor is genesis: it would certify at genesis. */
    case AtGenesis

    /** The announcing block's slot, its hash (what the claim is of and the certificate is over),
      * and the committee its slot seats, none when that is not known.
      */
    case Block(slot: Word64, rbHash: RbHash, committee: Option[TipCommittee])

  /** Why a claim is not established (`LeiosCertRejection`, `Leios/Cert.hs` 38-46 at
    * ouroboros-consensus ee9649b0), with the announcing block's hash for the trace.
    */
  enum Rejection derives CanEqual:
    case AfterGenesis

    /** Validating the block's header revealed nothing for its certificate to certify
      * (`certRbInfo`'s `SNothing`): an era without Leios, no certifiable announcement, or a
      * predecessor at the origin (`ChainSel.hs` 1536-1542 at ouroboros-consensus ee9649b0).
      */
    case NothingCertifiable
    case MissingCommittee(rbHash: RbHash)
    case InvalidCertificate(rbHash: RbHash, error: VerificationError)

    /** The rejection as chain selection refuses the block for it (`LeiosCertRejection`,
      * ouroboros-consensus ee9649b0 `Leios/Cert.hs` 38-46), which names no hash.
      */
    def certRejection: LeiosCertRejection = this match
      case AfterGenesis                 => LeiosCertRejection.AtGenesis
      case NothingCertifiable           => LeiosCertRejection.WithoutCommittee
      case MissingCommittee(_)          => LeiosCertRejection.WithoutCommittee
      case InvalidCertificate(_, error) => LeiosCertRejection.Invalid(error)

  /** What checking a certifying block's claim decided (the branches of `checkLeiosCert`,
    * `Storage/ChainDB/Impl/ChainSel.hs` 1539-1558 at ouroboros-consensus ee9649b0).
    */
  enum Verdict derives CanEqual:
    /** An equal claim is recorded: the certificate is not checked at all. */
    case AlreadyEstablished

    /** Established as of the announcing block's slot: it belongs in the claims. */
    case Established(slot: Word64, rbHash: RbHash)
    case Rejected(rejection: Rejection)

  /** What `checkLeiosCert` decides of a claim (`ChainSel.hs` 1539-1550 at ouroboros-consensus
    * ee9649b0), reading and writing nothing: `leiosClaim`, then `isLeiosValidClaim`, then
    * `verifyLeiosClaim` (`Leios/Cert.hs` 50-93). A held claim skips the check, so several
    * certifying blocks making one claim cost one check. A failure of the native BLS backend is no
    * verdict.
    */
  def decide(
      claims: LeiosValidClaims,
      announcing: Announcing,
      cert: Certificate
  ): Either[BlsError.Backend, Verdict] =
    announcing match
      case Announcing.AtGenesis => Right(Verdict.Rejected(Rejection.AfterGenesis))
      case Announcing.Block(slot, rbHash, committee) =>
        if claims.contains(LeiosClaim(slot, rbHash)) then Right(Verdict.AlreadyEstablished)
        else
          committee match
            case None => Right(Verdict.Rejected(Rejection.MissingCommittee(rbHash)))
            case Some(TipCommittee(members, threshold)) =>
              Certificate.verify(members, threshold, rbHash, cert) match
                case Right(_)                       => Right(Verdict.Established(slot, rbHash))
                case Left(native: BlsError.Backend) => Left(native)
                case Left(invalid: VerificationError) =>
                  Right(Verdict.Rejected(Rejection.InvalidCertificate(rbHash, invalid)))
