// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import cats.data.NonEmptyVector
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}

/** A seat: its weight and, if the pool registered a key with a valid proof of possession, the key.
  * A seat without a key is *keyless*: it counts toward the committee but cannot sign.
  */
final case class Seat(weight: Weight, key: Option[VerificationKey])

/** A pool's candidacy for a committee: identity (for the tie-break), stake, optional registered
  * key.
  */
final case class Candidate(
    poolId: Bytes,
    stake: Weight,
    registered: Option[(VerificationKey, ProofOfPossession)]
)

/** The ordered seats of an epoch's voting committee, of the network's vote scheme ([[VoteScheme]]):
  * a BLS committee ([[Committee]]) or an FN-DSA-512 one ([[FnDsaCommittee]]). Order is the voter
  * indexing.
  */
sealed trait VotingCommittee:
  def size: Int

  /** Sum of all seat weights. */
  def totalWeight: Weight

  /** The weight of a seat, and whether it holds a key, none outside the committee. */
  def seatWeight(id: SeatId): Option[(Weight, Boolean)]

  def scheme: VoteScheme = this match
    case _: Committee      => VoteScheme.Bls
    case _: FnDsaCommittee => VoteScheme.FnDsa512

/** The ordered seats of an epoch's BLS voting committee. Order is the voter indexing. */
final class Committee private (val seats: Vector[Seat]) extends VotingCommittee:
  def size: Int = seats.size

  lazy val totalWeight: Weight = seats.foldLeft(Weight.zero)((a, s) => a + s.weight)

  def seatWeight(id: SeatId): Option[(Weight, Boolean)] =
    seat(id).map(s => (s.weight, s.key.isDefined))

  def seat(id: SeatId): Option[Seat] = seats.lift(id.index)

  /** `getLeiosSeatId` (cardano-base c1e1ed8d `cardano-crypto-leios/src/Cardano/Crypto/
    * Leios.hs:187-200`): the seat of a key, the smallest index of a seat holding it when the
    * committee holds it twice, none when it holds it not. A committee holds no more seats than a
    * seat id names ([[Committee.honoured]]), so every index is one.
    */
  def seatOf(key: VerificationKey): Option[SeatId] =
    Option(seats.indexWhere(_.key.contains(key))).filter(_ >= 0).map(SeatId.unsafe)

object Committee:
  /** Seats in the given order. A key whose proof of possession fails is dropped (keyless seat), as
    * `mkLeiosCommittee` does; each proof is checked once, here.
    */
  def fromSeats(
      seats: Vector[(Weight, Option[(VerificationKey, ProofOfPossession)])]
  ): Either[BlsError, Committee] =
    honoured(seats.map { case (w, reg) =>
      Seat(
        w,
        reg.flatMap { case (vk, pop) => MinSig.verifyPossession(vk, pop).toOption.map(_ => vk) }
      )
    })

  /** Seats whose keys were already admitted: the committee the ledger seated, each key's proof of
    * possession checked when it was selected (`mkLeiosCommittee`, cardano-base c1e1ed8d
    * `cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:154-169`), so no proof is checked again.
    */
  def honoured(seats: Vector[Seat]): Either[BlsError, Committee] =
    if seats.sizeIs > SeatId.maxIndex + 1 then Left(BlsError.CommitteeTooLarge(seats.size))
    else Right(new Committee(seats))

  /** CIP-164 seating: the top `size` candidates by stake descending, ties by pool id ascending
    * (unsigned byte order); position is the seat index.
    */
  def select(candidates: Vector[Candidate], size: Int): Either[BlsError, Committee] =
    val ordered = candidates
      .sortWith { (a, b) =>
        val c = Ordering[Weight].compare(b.stake, a.stake)
        if c != 0 then c < 0 else a.poolId.compareTo(b.poolId) < 0
      }
      .take(math.max(size, 0))
    fromSeats(ordered.map(c => (c.stake, c.registered)))

/** A seat of an FN-DSA-512 committee: its weight and, if its pool registered an FN-DSA-512 voting
  * key whose proof of possession verifies, the key.
  */
final case class FnDsaSeat(weight: Weight, key: Option[FnDsaVoteKey])

/** The ordered seats of an epoch's FN-DSA-512 voting committee, as Dingo's post-quantum prototype
  * seats it (dingo 679bebd `ledger/leios/manager.go:597-627`): the seats of the BLS selection, each
  * keyed by its pool's FN-DSA-512 key. Order is the voter indexing.
  */
final class FnDsaCommittee private (val seats: Vector[FnDsaSeat]) extends VotingCommittee:
  def size: Int = seats.size

  lazy val totalWeight: Weight = seats.foldLeft(Weight.zero)((a, s) => a + s.weight)

  def seatWeight(id: SeatId): Option[(Weight, Boolean)] =
    seat(id).map(s => (s.weight, s.key.isDefined))

  def seat(id: SeatId): Option[FnDsaSeat] = seats.lift(id.index)

  /** The seat of a key, the smallest index of a seat holding it. */
  def seatOf(key: FnDsaVoteKey): Option[SeatId] =
    Option(seats.indexWhere(_.key.contains(key))).filter(_ >= 0).map(SeatId.unsafe)

object FnDsaCommittee:
  /** Seats whose keys were already admitted, each key's proof of possession checked when it was
    * read ([[FnDsaVotes.verifiedKey]]).
    */
  def honoured(seats: Vector[FnDsaSeat]): Either[BlsError, FnDsaCommittee] =
    if seats.sizeIs > SeatId.maxIndex + 1 then Left(BlsError.CommitteeTooLarge(seats.size))
    else Right(new FnDsaCommittee(seats))

/** A vote: `[announcing_rb_hash, voter_id, vote_signature]` (the Blueprint and CIP wire form). */
final case class Vote(announcingRbHash: RbHash, voter: SeatId, signature: VoteSignature):
  def encode: Bytes =
    Cbor
      .encode(
        Value.Arr(
          Vector(
            Wire.node(Value.ByteString(announcingRbHash.bytes)),
            Wire.node(Value.UInt(BigInt(voter.index))),
            Wire.node(Value.ByteString(signature.bytes))
          )
        )
      )
      .toOption
      .getOrElse(Bytes.empty) // unreachable: fixed small shape, no limit can be hit

object Vote:
  /** A vote with a BLS signature. */
  def apply(announcingRbHash: RbHash, voter: SeatId, signature: Signature): Vote =
    Vote(announcingRbHash, voter, VoteSignature.Bls(signature))

  def sign(sk: SecretKey, voter: SeatId, announcingRbHash: RbHash): Either[BlsError, Vote] =
    MinSig.sign(sk, announcingRbHash.signable).map(Vote(announcingRbHash, voter, _))

  /** The seat's key must exist; the signature must verify over the announcing hash, under the
    * committee's scheme. Returns the voter's weight (the committee-relative meaning of a valid
    * vote). A signature of the other scheme does not verify.
    */
  def verify(committee: VotingCommittee, vote: Vote): Either[BlsError, Weight] =
    committee match
      case c: Committee =>
        c.seat(vote.voter) match
          case None                => Left(BlsError.SignerNotInCommittee(vote.voter))
          case Some(Seat(_, None)) => Left(BlsError.SeatHasNoKey(vote.voter))
          case Some(Seat(w, Some(vk))) =>
            vote.signature match
              case VoteSignature.Bls(s) =>
                MinSig.verify(vk, vote.announcingRbHash.signable, s).map(_ => w)
              case VoteSignature.Pq(_) => Left(BlsError.SignatureInvalid)
      case c: FnDsaCommittee =>
        c.seat(vote.voter) match
          case None                     => Left(BlsError.SignerNotInCommittee(vote.voter))
          case Some(FnDsaSeat(_, None)) => Left(BlsError.SeatHasNoKey(vote.voter))
          case Some(FnDsaSeat(w, Some(vk))) =>
            Either.cond(
              FnDsaVotes.verifiesVote(vk, vote.announcingRbHash.bytes, vote.signature.bytes),
              w,
              BlsError.SignatureInvalid
            )

  /** Strict decode: canonical (shortest-form, definite-length) CBOR, exactly three fields. */
  def decode(bytes: Bytes): Either[BlsError, Vote] =
    for
      fields <- Wire.array(bytes, 3)
      hashBytes <- Wire.bytes(fields, 0)
      voter <- Wire.unsigned(fields, 1)
      sigBytes <- Wire.bytes(fields, 2)
      hash <- RbHash
        .fromBytes(hashBytes)
        .toRight(BlsError.MalformedCbor(CborFault.HashNotThirtyTwoBytes(hashBytes.size)))
      seat <-
        if voter > BigInt(SeatId.maxIndex) then
          Left(BlsError.MalformedCbor(CborFault.SeatAbove16Bits))
        else SeatId.fromInt(voter.toInt)
      sig <- Signature.fromBytes(sigBytes)
    yield Vote(hash, seat, sig)

/** `[signers : bytes .size (0 .. 8192), signature : bytes .size 48]` of the Dijkstra block body; on
  * an FN-DSA-512 network the signature is a vote list ([[CertificateSignature.Pq]]).
  */
final case class Certificate(signers: Signers, signature: CertificateSignature):
  def encode: Bytes =
    Cbor
      .encode(
        Value.Arr(
          Vector(
            Wire.node(Value.ByteString(signers.bytes)),
            Wire.node(Value.ByteString(signature.bytes))
          )
        ),
        Cbor.Limits.Unbounded
      )
      .toOption
      .getOrElse(Bytes.empty) // unreachable: unbounded encoding of valid byte strings

object Certificate:
  /** A certificate with a BLS signature. */
  def apply(signers: Signers, signature: Signature): Certificate =
    Certificate(signers, CertificateSignature.Bls(signature))

  /** The certificate of a vote state's votes, each verified, under the committee's scheme: the BLS
    * aggregate ([[aggregateLeiosCert]]), or the FN-DSA-512 vote list ([[FnDsaVotes.listed]]). A
    * signature of the other scheme, which no verified vote holds, is refused.
    */
  def ofVotes(
      committee: VotingCommittee,
      votes: Map[SeatId, VoteSignature]
  ): Either[BlsError, Certificate] =
    committee match
      case c: Committee =>
        votes.toVector
          .traverse {
            case (s, VoteSignature.Bls(sig)) => Right(s -> sig)
            case (_, VoteSignature.Pq(_))    => Left(BlsError.SignatureInvalid)
          }
          .flatMap(bls => aggregateLeiosCert(c, bls.toMap))
      case c: FnDsaCommittee =>
        votes.toVector
          .traverse {
            case (s, VoteSignature.Pq(o))  => Right(s -> o)
            case (_, VoteSignature.Bls(_)) => Left(BlsError.SignatureInvalid)
          }
          .flatMap(pq => FnDsaVotes.listed(c, pq.toMap))

  /** Aggregate the votes (one signature per seat, all over the same hash). Every seat must be in
    * the committee and keyed. The bitfield is `ceil(seats / 8)` bytes.
    */
  def aggregate(
      committee: VotingCommittee,
      votes: Map[SeatId, Signature]
  ): Either[BlsError, Certificate] =
    committee match
      case c: Committee => aggregateBls(c, votes)
      // BLS signatures aggregate for no FN-DSA-512 committee
      case _: FnDsaCommittee => Left(BlsError.SignatureInvalid)

  private def aggregateBls(
      committee: Committee,
      votes: Map[SeatId, Signature]
  ): Either[BlsError, Certificate] =
    if votes.isEmpty then Left(BlsError.NoSigners)
    else
      val ordered = votes.toVector.sortBy(_._1.index)
      for
        _ <- ordered
          .collectFirst {
            case (s, _) if committee.seat(s).isEmpty => BlsError.SignerNotInCommittee(s)
            case (s, _) if committee.seat(s).exists(_.key.isEmpty) => BlsError.SeatHasNoKey(s)
          }
          .toLeft(())
        signers <- Signers.of(committee.size, votes.keySet)
        sig <- MinSig.aggregateSignatures(ordered.map(_._2))
      yield Certificate(signers, sig)

  /** `aggregateLeiosCert` (cardano-base c1e1ed8d `cardano-crypto-leios/src/Cardano/Crypto/
    * Leios.hs:227-263`), the reference's own aggregation, which the vote state assembles its
    * certificates with: a committee a seat id can address, every seat within the committee, then
    * the signatures summed in seat order (`aggregateSigsDSIGN` of `Map.elems`, refusing none or an
    * identity sum). Unlike [[aggregate]] it does not refuse a keyless seat: the reference checks
    * keys when it validates each vote, and a committee that changed since may hold the seat
    * keyless.
    */
  def aggregateLeiosCert(
      committee: Committee,
      votes: Map[SeatId, Signature]
  ): Either[BlsError, Certificate] =
    for
      signers <- Signers.of(committee.size, votes.keySet)
      sig <- MinSig.aggregateSignatures(votes.toVector.sortBy(_._1.index).map(_._2))
    yield Certificate(signers, sig)

  /** `verifyLeiosCert` (cardano-base c1e1ed8d `cardano-crypto-leios/src/Cardano/Crypto/
    * Leios.hs:289-340`): the certificate over `message` (the announcing RB hash) against a
    * committee and the weight its signers must reach, in the reference's order: a committee a
    * `Word16` seat id can address, a bitfield of `ceil(seats / 8)` bytes (bits at or beyond the
    * committee size ignored), no signer on a keyless seat, the signers' exact summed weight at
    * least `required`, then one pairing check against the sum of the signers' keys. Returns that
    * weight. No signer is no special case: the weight is zero, and the empty key sum fails as
    * `InvalidSignature` when nothing is required. A failure of the native library is
    * [[BlsError.Backend]], no verdict on the certificate.
    */
  def verify(
      committee: VotingCommittee,
      required: Weight,
      message: RbHash,
      cert: Certificate
  ): Either[VerificationError | BlsError.Backend, Weight] =
    committee match
      case c: Committee      => verifyBls(c, required, message, cert)
      case c: FnDsaCommittee => FnDsaVotes.verifyCertificate(c, required, message, cert)

  private def verifyBls(
      committee: Committee,
      required: Weight,
      message: RbHash,
      cert: Certificate
  ): Either[VerificationError | BlsError.Backend, Weight] =
    val n = committee.size
    for
      _ <- Either.cond[VerificationError | BlsError.Backend, Unit](
        n <= SeatId.maxIndex + 1,
        (),
        VerificationError.MalformedCommittee(n)
      )
      members <- cert.signers.members(n).toRight(VerificationError.MalformedSigners)
      seats = members.map(m => (m, committee.seats(m.index)))
      _ <- NonEmptyVector
        .fromVector(seats.collect { case (m, Seat(_, None)) => m })
        .map(VerificationError.SignerWithoutKey(_))
        .toLeft(())
      weight = seats.foldLeft(Weight.zero)((a, s) => a + s._2.weight)
      _ <- Either.cond(
        Ordering[Weight].gteq(weight, required),
        (),
        VerificationError.InsufficientWeight(weight)
      )
      signature <- cert.signature match
        case CertificateSignature.Bls(s) => Right(s)
        case CertificateSignature.Pq(_)  => Left(VerificationError.InvalidSignature)
      _ <- MinSig
        .verifyAggregate(seats.flatMap(_._2.key), message.signable, signature)
        .left
        .map(signatureVerdict)
    yield weight

  /** A failure of the key sum or of the pairing check as `verifyLeiosCert` reads it: any one is
    * `InvalidSignature` (`first (const InvalidSignature)`, cardano-base c1e1ed8d
    * `cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:317-321`), but a failure of the native
    * library, which is no verdict. Only the first three cases arise there; the rest are named so
    * that a new case is judged here.
    */
  private def signatureVerdict(e: BlsError): VerificationError | BlsError.Backend = e match
    case native: BlsError.Backend => native
    case BlsError.EmptyAggregate | BlsError.AggregateIsInfinity(_) | BlsError.SignatureInvalid |
        BlsError.WrongLength(_, _, _) | BlsError.NotCompressed(_) | BlsError.MalformedPoint(_) |
        BlsError.NotInSubgroup(_) | BlsError.Infinity(_) | BlsError.InvalidScalar |
        BlsError.ProofOfPossessionInvalid | BlsError.SeatOutOfRange(_) |
        BlsError.CommitteeTooLarge(_) | BlsError.NoSigners | BlsError.SignerNotInCommittee(_) |
        BlsError.SeatHasNoKey(_) | BlsError.MalformedCbor(_) | BlsError.VoteListTooLarge(_) =>
      VerificationError.InvalidSignature

  /** Strict decode: canonical CBOR, two fields, bitfield at most 8192 bytes, a signature point of
    * the subgroup ([[fromFields]]).
    */
  def decode(bytes: Bytes): Either[BlsError, Certificate] =
    for
      fields <- Wire.array(bytes, 2)
      signerBytes <- Wire.bytes(fields, 0)
      sigBytes <- Wire.bytes(fields, 1)
      cert <- fromFields(signerBytes, sigBytes)
    yield cert

  /** The certificate of a bitfield of at most 8192 bytes and a signature point of the subgroup,
    * whatever CBOR framing the two byte strings came in: the checks `DecCBOR LeiosCert` makes on
    * the decoded fields (cardano-ledger-binary `Decoding/DecCBOR.hs:721-736`, cardano-ledger
    * 9df9f98c), the signature as [[Signature.decoded]] reads it, so the identity decodes, as there.
    */
  def fromFields(signerBytes: Bytes, sigBytes: Bytes): Either[BlsError, Certificate] =
    fromFields(signerBytes, sigBytes, enforceSignerLimit = true)

  /** [[fromFields]], optionally enforcing the 8192-byte signer limit (`enforceSignerLimit = true`
    * for release 11.2 / Leios, `false` for release 11.1 `048b78d2` `DecCBOR.hs:627-635`).
    */
  def fromFields(
      signerBytes: Bytes,
      sigBytes: Bytes,
      enforceSignerLimit: Boolean
  ): Either[BlsError, Certificate] =
    for
      signers <-
        if enforceSignerLimit then
          Signers
            .fromBytes(signerBytes)
            .toRight(BlsError.MalformedCbor(CborFault.SignersTooLong(signerBytes.size)))
        else Right(Signers.fromBytesUnbounded(signerBytes))
      sig <- Signature.decoded(sigBytes)
    yield Certificate(signers, sig)

/** Strict, canonical CBOR plumbing for the two wire shapes. */
private object Wire:
  def node(v: Value): Node = Node(v, Bytes.empty)

  /** The fields of a definite array of `arity` items, rejecting anything not in shortest form. */
  def array(bytes: Bytes, arity: Int): Either[BlsError, Vector[Value]] =
    for
      n <- Cbor.decode(bytes).left.map(cause => BlsError.MalformedCbor(CborFault.Syntax(cause)))
      canonical <- Cbor
        .encode(n.value)
        .left
        .map(cause => BlsError.MalformedCbor(CborFault.Syntax(cause)))
      _ <- Either.cond(
        canonical == bytes,
        (),
        BlsError.MalformedCbor(CborFault.NonCanonicalEncoding)
      )
      items <- n.value match
        case Value.Arr(xs) => Right(xs.map(_.value))
        case _             => Left(BlsError.MalformedCbor(CborFault.NotAnArray))
      _ <- Either.cond(
        items.sizeIs == arity,
        (),
        BlsError.MalformedCbor(CborFault.WrongArity(arity, items.size))
      )
    yield items

  def bytes(fields: Vector[Value], i: Int): Either[BlsError, Bytes] = fields(i) match
    case Value.ByteString(b) => Right(b)
    case _                   => Left(BlsError.MalformedCbor(CborFault.FieldNotBytes(i)))

  def unsigned(fields: Vector[Value], i: Int): Either[BlsError, BigInt] = fields(i) match
    case Value.UInt(n) => Right(n)
    case _             => Left(BlsError.MalformedCbor(CborFault.FieldNotUnsigned(i)))
