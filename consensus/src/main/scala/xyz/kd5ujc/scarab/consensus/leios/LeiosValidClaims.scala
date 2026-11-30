// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Order
import cats.data.NonEmptySet
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, Certificate, RbHash, VerificationError}
import xyz.kd5ujc.scarab.protocol.EbHash
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What a claim records (`Claim`, `LeiosValidClaims.hs` 58-65 at ouroboros-consensus 2416493b): the
  * slot of the announcing block, and the endorser block it announced, none when it could not be
  * named (the announcing block is no longer held, or announced nothing). A claim without one still
  * spares its certificate a second check; it cannot list an endorser block to fetch.
  */
final case class ValidClaim(slot: Word64, fields: Option[AnnouncementFields]) derives CanEqual

/** The claims known to be certified (`ValidClaims`, `LeiosValidClaims.hs` 67-90 at 2416493b): each
  * by the hash of its announcing block (an ordered map, as the keys a peer chooses are kept, never
  * hashed), the same hashes by the announcing block's slot (so that pruning takes a range), and the endorser block certified for each election, which the fetch
  * logic moves that election's focus onto ([[LeiosOutstanding.focusCertifiedEb]]). The three agree
  * by construction: the constructor is private, and [[inserted]] and [[pruned]] change all three in
  * one step.
  */
final case class LeiosValidClaims private (
    slotOfClaim: SortedMap[RbHash, ValidClaim],
    claimsBySlot: SortedMap[Word64, NonEmptySet[RbHash]],
    certifiedEbs: SortedMap[ElId, AnnouncementFields]
):
  import LeiosOrders.given
  import LeiosValidClaims.rbHashOrder

  /** `insertValidClaim` (`LeiosValidClaims.hs` 98-113): the claim of `rbHash`, as of the announcing
    * block's `slot`, with what that block announced; a claim already recorded is kept as it is. A
    * second endorser block certified for an election replaces the first, the last-claim-wins of
    * `focusElection`.
    */
  def inserted(slot: Word64, fields: Option[AnnouncementFields], rbHash: RbHash): LeiosValidClaims =
    if slotOfClaim.contains(rbHash) then this
    else
      LeiosValidClaims(
        slotOfClaim.updated(rbHash, ValidClaim(slot, fields)),
        claimsBySlot.updatedWith(slot) {
          case Some(held) => Some(held.add(rbHash))
          case None       => Some(NonEmptySet.one(rbHash))
        },
        fields.fold(certifiedEbs)(f => certifiedEbs.updated(f.election, f))
      )

  /** `memberValidClaim` (`LeiosValidClaims.hs` 115-116). */
  def contains(rbHash: RbHash): Boolean = slotOfClaim.contains(rbHash)

  /** `isCertifiedEb` (`LeiosValidClaims.hs` 118-122): whether a certified claim announced `ebHash`
    * for `election`.
    */
  def isCertifiedEb(election: ElId, ebHash: EbHash): Boolean =
    certifiedEbs.get(election).exists(_.ebHash == ebHash)

  /** `pruneValidClaims` (`LeiosValidClaims.hs` 124-154): the claims announced strictly before
    * `immutableSlot` are forgotten, with the certified endorser block of each one's election; the
    * immutable tip's own announcement is kept.
    */
  def pruned(immutableSlot: Word64): LeiosValidClaims =
    val (dropped, kept) = claimsBySlot.span((slot, _) => Ordering[Word64].lt(slot, immutableSlot))
    val hashes = dropped.valuesIterator.flatMap(_.toSortedSet).toVector
    val claims = hashes.flatMap(slotOfClaim.get)
    LeiosValidClaims(
      slotOfClaim -- hashes,
      kept,
      claims.foldLeft(certifiedEbs)((ebs, claim) =>
        claim.fields.fold(ebs)(f => ebs - f.election)
      )
    )

  /** `sizeValidClaims` (`LeiosValidClaims.hs` 156-157). */
  def size: Int = slotOfClaim.size

object LeiosValidClaims:
  /** `emptyValidClaims` (`LeiosValidClaims.hs` 94-95). */
  val empty: LeiosValidClaims =
    import LeiosOrders.given
    LeiosValidClaims(SortedMap.empty, SortedMap.empty, SortedMap.empty)

  /** `RbHash`'s order (`Leios/Types.hs` 147-148 at 2416493b), for the sets of hashes by slot. */
  private[leios] given rbHashOrder: Order[RbHash] = Order.fromOrdering(using LeiosOrders.rbHashOrdering)

  /** What is known of the block that announced the endorser block a certifying block certifies,
    * which is that block's predecessor (`Announcing`, `LeiosValidClaims.hs` 163-175).
    */
  enum Announcing:
    /** The certifying block's predecessor is genesis: it would certify at genesis. */
    case AtGenesis

    /** The announcing block's slot, its hash (what the claim is of and the certificate is over),
      * and the committee its slot seats, none when that is not known.
      */
    case Block(slot: Word64, rbHash: RbHash, committee: Option[TipCommittee])

  /** Why a claim is not established (`LeiosForecastRejection`, `LeiosDemoTypes.hs` at 2416493b). */
  enum Rejection derives CanEqual:
    case AfterGenesis
    case MissingCommittee(rbHash: RbHash)
    case InvalidCertificate(rbHash: RbHash, error: VerificationError)

  /** What to do with a certifying block's claim (`ClaimVerdict`, `LeiosValidClaims.hs` 177-191). */
  enum Verdict derives CanEqual:
    /** An equal claim is recorded: the certificate is not checked at all. */
    case AlreadyEstablished

    /** Established as of the announcing block's slot: it belongs in the claims. */
    case Established(slot: Word64, rbHash: RbHash)
    case Rejected(rejection: Rejection)

  /** `decideClaim` (`LeiosValidClaims.hs` 193-211): the whole of what the certificate precheck
    * decides, reading and writing nothing. A recorded claim skips the check, so several certifying
    * blocks making one claim cost one check. A failure of the native BLS backend is no verdict.
    */
  def decide(
      claims: LeiosValidClaims,
      announcing: Announcing,
      cert: Certificate
  ): Either[BlsError.Backend, Verdict] =
    announcing match
      case Announcing.AtGenesis => Right(Verdict.Rejected(Rejection.AfterGenesis))
      case Announcing.Block(slot, rbHash, committee) =>
        if claims.contains(rbHash) then Right(Verdict.AlreadyEstablished)
        else
          committee match
            case None => Right(Verdict.Rejected(Rejection.MissingCommittee(rbHash)))
            case Some(TipCommittee(members, threshold)) =>
              Certificate.verify(members, threshold, rbHash, cert) match
                case Right(_)                         => Right(Verdict.Established(slot, rbHash))
                case Left(native: BlsError.Backend)   => Left(native)
                case Left(invalid: VerificationError) =>
                  Right(Verdict.Rejected(Rejection.InvalidCertificate(rbHash, invalid)))
