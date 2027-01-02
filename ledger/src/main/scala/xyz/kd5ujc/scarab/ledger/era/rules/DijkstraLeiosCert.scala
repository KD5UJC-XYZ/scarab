// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Eval, Monad}
import cats.data.NonEmptyVector
import cats.mtl.{Ask, Raise}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.crypto.bls.{
  BlsError,
  Certificate,
  Committee,
  FnDsaCommittee,
  FnDsaSeat,
  RbHash,
  Seat,
  VerificationError,
  VerificationKey,
  VotingCommittee,
  Weight
}
import xyz.kd5ujc.scarab.ledger.{LeiosCertificationDefect, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.W16
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.ledger.era.Relation.*
import xyz.kd5ujc.scarab.ledger.era.dijkstra.Milliseconds32
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Sts}
import xyz.kd5ujc.scarab.ledger.state.{
  Dijkstra,
  EpochNo,
  EraTag,
  Hash32,
  LeiosCommittee,
  LeiosCommitteeError,
  LeiosSeatKeys,
  LeiosSeating,
  SlotNo,
  UnitInterval
}

// LEIOSCERT as the Leios build writes it (cardano-ledger 2db03976,
// `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/LeiosCert.hs`, cardano-ledger ce1ee02e2):
// the certificate of the endorser block the last block announced, judged by Dijkstra's BBODY
// (`Rules/Bbody.hs:464-488`, 295d9c750) against the committee of the block's environment.

/** `LeiosCertEnv` (`Dijkstra/Rules/LeiosCert.hs:46-56`, cardano-ledger 2db03976).
  *
  * @param currentSlotNo
  *   the slot of the certifying block
  * @param announcementSlotNo
  *   the slot of the block whose header announced the endorser block
  * @param announcedInBlockHeader
  *   the hash of that header, which the certificate signs
  * @param leiosCommittee
  *   the committee of the block's environment, its seats' keys decoded once by the caller
  *   ([[DijkstraLeiosCert.committee]]) and read only where the signature is checked, as the
  *   reference's lazy field is
  * @param threshold
  *   `ppLeiosQuorumStakeThreshold`
  */
final case class LeiosCertEnv(
    currentSlotNo: SlotNo,
    announcementSlotNo: SlotNo,
    announcedInBlockHeader: Hash32,
    leiosCommittee: Eval[Either[LeiosCertificationDefect, VotingCommittee]],
    threshold: UnitInterval,
    announcementPeriodLength: Milliseconds32,
    votePeriodLength: Milliseconds32,
    diffusionPeriodLength: Milliseconds32
)

/** `data DijkstraLeiosCertPredFailure era` (`Dijkstra/Rules/LeiosCert.hs:58-66`, cardano-ledger
  * 2db03976), its constructors in the order of their tags (0 to 6, `:68-77`).
  */
enum DijkstraLeiosCertPredFailure[E <: EraTag]:
  /** The certifying block's slot (supplied) and the earliest a certificate may be in (expected). */
  case LeiosCertTooEarly(mismatch: Mismatch[RelGTEQ, SlotNo])

  /** The certifying block's epoch (supplied) and the announcing block's (expected). */
  case LeiosCertAnnouncedInPreviousEpoch(mismatch: Mismatch[RelEQ, EpochNo])

  /** The committee has more seats than a seat id names: their number. */
  case LeiosCertMalformedCommittee(seats: Int)

  /** The signers' bitfield is not as long as the committee's seats need. */
  case LeiosCertMalformedSigners()

  /** The signers whose seats hold no key, in seat order. */
  case LeiosCertSignersWithoutKey(seats: NonEmptyVector[Unsigned[W16]])

  /** The signers' weight (supplied) and the threshold (expected). */
  case LeiosCertInsufficientWeight(mismatch: Mismatch[RelGTEQ, Rational])

  /** The aggregate signature does not verify. */
  case LeiosCertInvalidSignature()

object DijkstraLeiosCertPredFailure:
  given [E <: EraTag]: CanEqual[DijkstraLeiosCertPredFailure[E], DijkstraLeiosCertPredFailure[E]] =
    CanEqual.derived

/** LEIOSCERT of Dijkstra (`Dijkstra/Rules/LeiosCert.hs`, cardano-ledger 2db03976). */
object DijkstraLeiosCert:
  /** The certificate's message: the announcing header's hash, its 32 bytes (`hashToBytes
    * (extractHash lseAnnouncedInBlockHeader)`, `LeiosCert.hs:134-138`, cardano-ledger cf400247),
    * signed as [[RbHash.signable]], the one place of that format (rc-2026w48 verified the hash's
    * CBOR instead, cardano-ledger 17c3bda47); the hash as a 32-byte header hash always reads as an
    * [[RbHash]].
    */
  def message(announcedInBlockHeader: Hash32): Either[LeiosCertificationDefect, RbHash] =
    RbHash
      .fromBytes(announcedInBlockHeader.bytes)
      .toRight(LeiosCertificationDefect.HeaderHashWidth(announcedInBlockHeader.bytes.size))

  /** The committee of a seated ledger committee (`LeiosCommittee`, cardano-base's, whose keys the
    * reference holds decoded): each seat's weight its pool's stake ratio, and its key, honoured
    * when it was seated (`mkLeiosCommittee`, cardano-base c1e1ed8d `cardano-crypto-leios/src/
    * Cardano/Crypto/Leios.hs:154-169`), decoded without checking its proof of possession again. A
    * key that does not decode or a committee of more seats than a seat id names is a defect: the
    * selection seated only keys it decoded, at most a `Word16` of them.
    */
  def committee(seated: LeiosCommittee): Either[LeiosCertificationDefect, Committee] =
    seated.seats.zipWithIndex
      .traverse { (seat, index) =>
        seat.verificationKey
          .traverse(VerificationKey.fromBytes)
          .bimap(
            LeiosCertificationDefect.UndecodableSeatKey(index, _),
            Seat(Weight(seat.weight), _)
          )
      }
      .flatMap(Committee.honoured(_).leftMap(LeiosCertificationDefect.Unaddressable(_)))

  /** The committee of a seating, of its scheme: a BLS committee's keys its seats' own
    * ([[committee]]), an FN-DSA-512 committee's the keys its seats' pools registered
    * ([[xyz.kd5ujc.scarab.ledger.state.LeiosVoteKeys.seatKeys]]), one per seat.
    */
  def committee(seating: LeiosSeating): Either[LeiosCertificationDefect, VotingCommittee] =
    seating.keys match
      case LeiosSeatKeys.Bls => committee(seating.committee)
      case LeiosSeatKeys.FnDsa512(keys) =>
        val seats = seating.committee.seats
        Either
          .cond(
            keys.sizeIs == seats.size,
            seats.zip(keys).map((seat, key) => FnDsaSeat(Weight(seat.weight), key)),
            LeiosCertificationDefect.Seating(LeiosCommitteeError.SeatsNotOfPools)
          )
          .flatMap(FnDsaCommittee.honoured(_).leftMap(LeiosCertificationDefect.Unaddressable(_)))

  /** The length of `slot` in milliseconds (`slotLengthToMillisec (epochInfoSlotLength ei slot)`,
    * `LeiosCert.hs:111`, cardano-ledger 2db03976): the Shelley genesis's, or the Byron era's for a
    * slot of that era.
    */
  private def slotLengthMillis(globals: Globals, slot: SlotNo): BigInt =
    val geometry = globals.geometry
    if geometry.isByronSlot(slot.toBigInt) then geometry.byron.slotLengthMillis
    else BigInt(geometry.slotLengthMillis)

  /** The earliest slot a certificate of an endorser block announced in `announcementSlotNo` may be
    * in (`LeiosCert.hs:111-117`, cardano-ledger 2db03976): three announcement periods, a vote
    * period and a diffusion period, in milliseconds, rounded up to whole slots of the current
    * slot's length, after the announcement, the sum a `SlotNo` (`Word64`) that wraps. A slot length
    * that is not positive, which no genesis gives, is a defect, where the reference would divide by
    * zero.
    */
  def earliestSlot(globals: Globals, env: LeiosCertEnv): Either[LeiosCertificationDefect, SlotNo] =
    val slotLengthMs = slotLengthMillis(globals, env.currentSlotNo)
    val delayMs =
      3 * env.announcementPeriodLength.unMilliseconds32.value +
        env.votePeriodLength.unMilliseconds32.value +
        env.diffusionPeriodLength.unMilliseconds32.value
    // the slot: `SlotNo (fromInteger n)` keeps the low 64 bits, and `+` of `SlotNo` wraps
    Either.cond(
      slotLengthMs.signum > 0,
      SlotNo.fromUnsigned(
        (env.announcementSlotNo.toBigInt + (delayMs + slotLengthMs - 1) / slotLengthMs).toLong
      ),
      LeiosCertificationDefect.NonPositiveSlotLength(slotLengthMs)
    )

  /** `verifyLeiosCert` 's `VerificationError` as LEIOSCERT records it (`fromVerificationError`,
    * `LeiosCert.hs:127-132`, cardano-ledger 2db03976): the signers' weight against the threshold,
    * each seat id a `Word16`.
    */
  def fromVerificationError(
      threshold: Rational
  )(error: VerificationError): DijkstraLeiosCertPredFailure[Dijkstra] = error match
    case VerificationError.MalformedCommittee(n) =>
      DijkstraLeiosCertPredFailure.LeiosCertMalformedCommittee(n)
    case VerificationError.MalformedSigners =>
      DijkstraLeiosCertPredFailure.LeiosCertMalformedSigners()
    case VerificationError.SignerWithoutKey(seats) =>
      DijkstraLeiosCertPredFailure.LeiosCertSignersWithoutKey(
        seats.map(s => Unsigned.wrapping[W16](BigInt(s.index)))
      )
    case VerificationError.InsufficientWeight(weight) =>
      DijkstraLeiosCertPredFailure.LeiosCertInsufficientWeight(
        Mismatch[RelGTEQ, Rational](weight.value, threshold)
      )
    case VerificationError.InvalidSignature =>
      DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature()
    // Dingo's `ErrInvalidCertificate` (`validatePQCertificate`, dingo 679bebd
    // `ledger/leios/manager.go:1734-1737`), which the reference has no case of
    case VerificationError.MalformedVoteList(_) =>
      DijkstraLeiosCertPredFailure.LeiosCertInvalidSignature()

  /** `leiosCertTransition` (`Dijkstra/Rules/LeiosCert.hs:107-142`, cardano-ledger 2db03976), in the
    * reference's order:
    *   - the certifying block at or after the earliest slot ([[earliestSlot]],
    *     `LeiosCertTooEarly`);
    *   - in the epoch of the announcement (`LeiosCertAnnouncedInPreviousEpoch`);
    *   - only if nothing was recorded so far in the judgment (`whenFailureFree`), the certificate
    *     verified against the committee and the threshold over the announcing header's hash
    *     ([[message]], [[Certificate.verify]]), its failure recorded ([[fromVerificationError]]).
    *
    * The committee is decoded only there ([[LeiosCertEnv.leiosCommittee]]). A failure of the native
    * library is no verdict on the certificate: it is raised ([[LeiosCertificationDefect.Native]]),
    * as are the defects of the committee's decoding and the slot length.
    */
  def leiosCertTransition[F[_]: Monad](env: LeiosCertEnv, cert: Certificate)(using
      ask: Ask[F, Globals],
      judge: Judge[F, DijkstraLeiosCertPredFailure[Dijkstra]],
      defect: Raise[F, LeiosCertificationDefect]
  ): F[Unit] =
    val threshold = env.threshold.rational
    for
      globals <- ask.ask[Globals]
      earliest <- Sts.lift[F, LeiosCertificationDefect, SlotNo](earliestSlot(globals, env))
      _ <- Sts.predicate[F, DijkstraLeiosCertPredFailure[Dijkstra]](
        cats.Order[SlotNo].gteqv(env.currentSlotNo, earliest),
        DijkstraLeiosCertPredFailure.LeiosCertTooEarly(
          Mismatch[RelGTEQ, SlotNo](env.currentSlotNo, earliest)
        )
      )
      currentEpoch = EpochNo.fromUnsigned(
        globals.epochOf(env.currentSlotNo.toBigInt).toLong
      )
      announcementEpoch = EpochNo.fromUnsigned(
        globals.epochOf(env.announcementSlotNo.toBigInt).toLong
      )
      _ <- Sts.predicate[F, DijkstraLeiosCertPredFailure[Dijkstra]](
        currentEpoch == announcementEpoch,
        DijkstraLeiosCertPredFailure.LeiosCertAnnouncedInPreviousEpoch(
          Mismatch[RelEQ, EpochNo](currentEpoch, announcementEpoch)
        )
      )
      _ <- Sts.whenFailureFree[F, DijkstraLeiosCertPredFailure[Dijkstra]](
        Sts.validating[F, DijkstraLeiosCertPredFailure[Dijkstra]](
          for
            committee <- Sts.lift[F, LeiosCertificationDefect, VotingCommittee](
              env.leiosCommittee.value
            )
            rbHash <- Sts.lift[F, LeiosCertificationDefect, RbHash](
              message(env.announcedInBlockHeader)
            )
            _ <- Certificate.verify(committee, Weight(threshold), rbHash, cert) match
              case Right(_) => Monad[F].unit
              case Left(native: BlsError.Backend) =>
                defect.raise[LeiosCertificationDefect, Unit](
                  LeiosCertificationDefect.Native(native)
                )
              case Left(error: VerificationError) =>
                judge.fail(fromVerificationError(threshold)(error))
          yield ()
        )
      )
    yield ()
