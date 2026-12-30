// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import cats.data.NonEmptyVector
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

/** The ordered seats of an epoch's voting committee. Order is the voter indexing. */
final class Committee private (val seats: Vector[Seat]):
  def size: Int = seats.size

  /** Sum of all seat weights. */
  lazy val totalWeight: Weight = seats.foldLeft(Weight.zero)((a, s) => a + s.weight)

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

/** A vote: `[announcing_rb_hash, voter_id, vote_signature]` (the Blueprint and CIP wire form). */
final case class Vote(announcingRbHash: RbHash, voter: SeatId, signature: Signature):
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
  def sign(sk: SecretKey, voter: SeatId, announcingRbHash: RbHash): Either[BlsError, Vote] =
    MinSig.sign(sk, announcingRbHash.signable).map(Vote(announcingRbHash, voter, _))

  /** The seat's key must exist; the signature must verify over the announcing hash. Returns the
    * voter's weight (the committee-relative meaning of a valid vote).
    */
  def verify(committee: Committee, vote: Vote): Either[BlsError, Weight] =
    committee.seat(vote.voter) match
      case None                => Left(BlsError.SignerNotInCommittee(vote.voter))
      case Some(Seat(_, None)) => Left(BlsError.SeatHasNoKey(vote.voter))
      case Some(Seat(w, Some(vk))) =>
        MinSig.verify(vk, vote.announcingRbHash.signable, vote.signature).map(_ => w)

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

/** `[signers : bytes .size (0 .. 8192), signature : bytes .size 48]` of the Dijkstra block body. */
final case class Certificate(signers: Signers, signature: Signature):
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
  /** Aggregate the votes (one signature per seat, all over the same hash). Every seat must be in
    * the committee and keyed. The bitfield is `ceil(seats / 8)` bytes.
    */
  def aggregate(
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
      _ <- MinSig
        .verifyAggregate(seats.flatMap(_._2.key), message.signable, cert.signature)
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
        BlsError.KeyForgotten | BlsError.ProofOfPossessionInvalid | BlsError.SeatOutOfRange(_) |
        BlsError.CommitteeTooLarge(_) | BlsError.NoSigners | BlsError.SignerNotInCommittee(_) |
        BlsError.SeatHasNoKey(_) | BlsError.MalformedCbor(_) =>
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
