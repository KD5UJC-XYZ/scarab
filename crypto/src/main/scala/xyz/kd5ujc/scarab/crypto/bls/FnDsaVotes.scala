// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import cats.data.NonEmptyVector
import java.nio.charset.StandardCharsets
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject}
import xyz.kd5ujc.scarab.crypto.pq.jvm.{FnDsaKeygen, FnDsaSign, Signatures}

/** Leios votes and certificates of FN-DSA-512, as Dingo's post-quantum prototype makes and checks
  * them (dingo 679bebd `ledger/leios/pq.go`), which no reference has: a vote signs the 32 bytes of
  * the announcing block's hash behind a domain of its own, a key registration signs the key's
  * object behind another, each with `fndsa.Sign(nil, sk, DOMAIN_NONE, 0, domain || message)`
  * (`:95-121`), randomised; a certificate lists the signers' vote signatures in seat order in one
  * signature object (`:186-277`). Verification is the JVM's ([[Signatures.verifyObject]]),
  * whichever backend the node's other post-quantum checks use.
  */
object FnDsaVotes:
  /** `pqVoteDomain` (`pq.go:45`). */
  val VoteDomain: Bytes = ascii("dingo-leios-vote-fndsa512-v1\u0000")

  /** `pqKeyProofDomain` (`pq.go:48`). */
  val KeyProofDomain: Bytes = ascii("dingo-leios-vote-key-fndsa512-v1\u0000")

  /** `pqVoteSeedSize` (`pq.go:50`). */
  val SeedSize: Int = 32

  /** `pqVoteListEntryHeader` (`pq.go:53`): a voter id and a signature length, both `uint16` BE. */
  private val EntryHeader = 4

  /** The largest signature an entry's length can say (`pq.go:239-240`). */
  private val EntrySignatureMax = 0xffff

  /** `prototypeRbHashCborHeader` (dingo 679bebd `ledger/leios/bls.go:57`): the head of the hash's
    * CBOR encoding, the second message a certificate may be over (`PrototypeCertificateMessages`,
    * `:69-80`).
    */
  private val CborHashHead: Bytes = Bytes.wrap(Array[Byte](0x58.toByte, 0x20.toByte))

  /** Why a signing key is not made from a seed (`NewPQVoteSigningKey`, `pq.go:65-91`). */
  enum KeyFault derives CanEqual:
    case SeedSize(actual: Int)
    case Keygen(cause: FnDsaKeygen.Refusal)
    case Encoding(cause: PqObject.Malformed)

  /** Why a message is not signed (`signPQDomain`, `pq.go:102-121`). */
  enum SignFault derives CanEqual:
    case Signing(cause: FnDsaSign.Refusal)
    case Encoding(cause: PqObject.Malformed)

  /** Why a registered key is not honoured (`verifiedPQLeiosKey`, `pq.go:160-184`), in its order. */
  enum KeyRefusal derives CanEqual:
    /** The key is not a public key object. */
    case NotAKey(cause: PqObject.Malformed)

    /** The key is of another scheme than FN-DSA-512. */
    case OtherScheme(algorithm: PqAlgorithm)

    /** The proof of possession does not verify over the key's object. */
    case ProofInvalid

  /** A pool's FN-DSA-512 voting key: the signing key derived from its 32-byte seed and the object
    * of its public key. It renders as its public key only.
    */
  final class SigningKey private (private val signing: Bytes, val publicKey: FnDsaVoteKey):
    override def toString: String = s"FnDsaVotes.SigningKey(${publicKey.bytes.hex})"

  object SigningKey:
    /** `NewPQVoteSigningKey` (`pq.go:65-91`): `fndsa.KeyGen(9, seed)`, the key generation of the
      * FN-DSA KES leaf ([[FnDsaKeygen.fromSeed]]), and the public key encoded as an object.
      */
    def fromSeed(seed: Bytes): Either[KeyFault, SigningKey] =
      for
        _ <- Either.cond(seed.size == SeedSize, (), KeyFault.SeedSize(seed.size))
        pair <- FnDsaKeygen.fromSeed(seed).left.map(KeyFault.Keygen(_))
        signing = pair.signingKey
        _ = pair.erase()
        key <- PqObject
          .of(PqAlgorithm.FnDsa512, PqKind.PublicKey, pair.verifyingKey)
          .flatMap(o =>
            FnDsaVoteKey.fromObject(o).toRight(PqObject.Malformed.OtherKind(o.kind, o.kind))
          )
          .left
          .map(KeyFault.Encoding(_))
      yield new SigningKey(signing, key)

    private[bls] def signingOf(key: SigningKey): Bytes = key.signing

  /** `signPQDomain` (`pq.go:102-121`): the signature object of `domain || message`. */
  def sign(
      key: SigningKey,
      domain: Bytes,
      message: Bytes,
      entropy: FnDsaSign.Entropy
  ): Either[SignFault, PqObject] =
    FnDsaSign
      .sign(SigningKey.signingOf(key), Bytes.empty, domain ++ message, entropy)
      .left
      .map(SignFault.Signing(_))
      .flatMap(
        PqObject.of(PqAlgorithm.FnDsa512, PqKind.Signature, _).left.map(SignFault.Encoding(_))
      )

  /** The vote of `voter` for the block `announcingRbHash` announced (`signPQVote` over
    * `PrototypeVoteMessageBytes`, the hash's 32 bytes, `bls.go:62-64, 96-97`).
    */
  def vote(
      key: SigningKey,
      voter: SeatId,
      announcingRbHash: RbHash,
      entropy: FnDsaSign.Entropy
  ): Either[SignFault, Vote] =
    sign(key, VoteDomain, announcingRbHash.bytes, entropy)
      .map(o => Vote(announcingRbHash, voter, VoteSignature.Pq(o)))

  /** `PQRegistration` (`pq.go:144-156`): the proof of possession of the key, the signature of its
    * object under [[KeyProofDomain]].
    */
  def possessionProof(key: SigningKey, entropy: FnDsaSign.Entropy): Either[SignFault, PqObject] =
    sign(key, KeyProofDomain, key.publicKey.bytes, entropy)

  /** `verifiedPQLeiosKey` (`pq.go:160-184`): the key of a registration whose key is an FN-DSA-512
    * public key object and whose proof verifies over it.
    */
  def verifiedKey(publicKey: Bytes, proof: Bytes): Either[KeyRefusal, FnDsaVoteKey] =
    for
      obj <- PqObject.parseAs(publicKey, PqKind.PublicKey).left.map(KeyRefusal.NotAKey(_))
      key <- FnDsaVoteKey.fromObject(obj).toRight(KeyRefusal.OtherScheme(obj.algorithm))
      _ <- Either.cond(verifies(key, KeyProofDomain, publicKey, proof), (), KeyRefusal.ProofInvalid)
    yield key

  /** `verifyPQDomain` (`pq.go:130-139`): whether `signature` is a signature object that verifies
    * over `domain || message` under `key` (`pqcrypto.VerifyObject`); a malformed object and one
    * that does not verify are both a "no".
    */
  def verifies(key: FnDsaVoteKey, domain: Bytes, message: Bytes, signature: Bytes): Boolean =
    Signatures.verifyObject(key.bytes, domain ++ message, signature) == Right(true)

  /** `VerifyPQVoteSignature` (`pq.go:126-128`) of a vote over the announcing block's hash. */
  def verifiesVote(key: FnDsaVoteKey, announcingRbHash: Bytes, signature: Bytes): Boolean =
    verifies(key, VoteDomain, announcingRbHash, signature)

  /** `BuildPQEbCertificate` (`pq.go:194-277`): the certificate of verified votes, the signer
    * bitfield over the committee and, as its signature, the vote list: one entry per signer in
    * ascending seat order, `voter id (uint16 BE) || signature length (uint16 BE) || signature`, in
    * an object of [[PqAlgorithm.FnDsa512VoteList]]. A signature that is not a signature object of a
    * scheme other than KES's, or longer than an entry's length can say, is refused.
    */
  def listed(
      committee: FnDsaCommittee,
      votes: Map[SeatId, PqObject]
  ): Either[BlsError, Certificate] =
    val ordered = votes.toVector.sortBy(_._1.index)
    for
      _ <- Either.cond(votes.nonEmpty, (), BlsError.NoSigners)
      _ <- Either.cond(
        committee.size <= SeatId.maxIndex + 1,
        (),
        BlsError.CommitteeTooLarge(committee.size)
      )
      _ <- ordered
        .collectFirst {
          case (s, _) if s.index >= committee.size => BlsError.SignerNotInCommittee(s)
          case (_, o)
              if o.kind != PqKind.Signature || o.algorithm.isKes ||
                o.encoded.size > EntrySignatureMax =>
            BlsError.SignatureInvalid
        }
        .toLeft(())
      signers <- Signers.of(committee.size, votes.keySet)
      body = ordered.foldLeft(Bytes.empty) { case (acc, (s, o)) =>
        acc ++ uint16(s.index) ++ uint16(o.encoded.size) ++ o.encoded
      }
      list <- PqObject
        .of(PqAlgorithm.FnDsa512VoteList, PqKind.Signature, body)
        .left
        .map(_ => BlsError.VoteListTooLarge(body.size))
    yield Certificate(signers, CertificateSignature.Pq(list))

  /** `decodePQVoteList` (`pq.go:289-355`): the entries of a certificate's vote list, each a seat
    * and its signature's bytes, against a committee of `seats` and the seats its bitfield sets
    * (`members`), in Dingo's order: the signature a vote list, then each entry whole, of a
    * signature of at least one byte, of a seat of the committee, above the one before it; then as
    * many entries as set seats, each entry's seat set.
    */
  def entries(
      signature: CertificateSignature,
      seats: Int,
      members: Vector[SeatId]
  ): Either[VoteListFault, Vector[(SeatId, Bytes)]] =
    @tailrec
    def loop(
        rest: Bytes,
        acc: Vector[(SeatId, Bytes)]
    ): Either[VoteListFault, Vector[(SeatId, Bytes)]] =
      if rest.isEmpty then Right(acc)
      else
        (rest.bigEndian(0, 2), rest.bigEndian(2, 2)) match
          case (Some(voter), Some(size)) =>
            val v = voter.toInt
            val n = size.toInt
            val body = rest.drop(EntryHeader)
            if n == 0 || n > body.size then Left(VoteListFault.SignatureLength(v, n))
            else if v >= seats then Left(VoteListFault.VoterOutOfRange(v))
            else if acc.lastOption.exists(_._1.index >= v) then Left(VoteListFault.NotAscending(v))
            else loop(body.drop(n), acc :+ (SeatId.unsafe(v) -> body.take(n)))
          case _ => Left(VoteListFault.TruncatedEntry)
    for
      list <- signature match
        case CertificateSignature.Pq(o)
            if o.algorithm == PqAlgorithm.FnDsa512VoteList && o.kind == PqKind.Signature =>
          Right(o)
        case CertificateSignature.Pq(_) | CertificateSignature.Bls(_) =>
          Left(VoteListFault.NotAVoteList)
      listed <- loop(list.body, Vector.empty)
      _ <- Either.cond(
        members.sizeIs == listed.size,
        (),
        VoteListFault.CountMismatch(members.size, listed.size)
      )
      set = members.toSet
      _ <- listed.collectFirst { case (s, _) if !set.contains(s) => s.index } match
        case Some(v) => Left(VoteListFault.NotSigned(v))
        case None    => Right(())
    yield listed

  /** `ValidateDijkstraCertificate` with `validatePQCertificate` (dingo 679bebd
    * `ledger/leios/manager.go:1620-1659, 1728-1785`) against a committee and the weight its signers
    * must reach, in that order: a committee a seat id can address, a bitfield of `ceil(seats / 8)`
    * bytes, the vote list ([[entries]]), no signer on a keyless seat, the signers' summed weight at
    * least `required`, then every listed signature verifying over the announcing block's hash, else
    * every one over its CBOR encoding (`PrototypeCertificateMessages`, `bls.go:69-80`). Returns
    * that weight.
    */
  def verifyCertificate(
      committee: FnDsaCommittee,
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
      listed <- entries(cert.signature, n, members).left.map(VerificationError.MalformedVoteList(_))
      seats = listed.map((s, sig) => (s, committee.seats(s.index), sig))
      _ <- NonEmptyVector
        .fromVector(seats.collect { case (s, FnDsaSeat(_, None), _) => s })
        .map(VerificationError.SignerWithoutKey(_))
        .toLeft(())
      weight = seats.foldLeft(Weight.zero)((a, s) => a + s._2.weight)
      _ <- Either.cond(
        Ordering[Weight].gteq(weight, required),
        (),
        VerificationError.InsufficientWeight(weight)
      )
      keyed = seats.collect { case (_, FnDsaSeat(_, Some(k)), sig) => (k, sig) }
      _ <- Either.cond(
        Vector(message.bytes, CborHashHead ++ message.bytes).exists(m =>
          keyed.forall((k, sig) => verifies(k, VoteDomain, m, sig))
        ),
        (),
        VerificationError.InvalidSignature
      )
    yield weight

  private def uint16(n: Int): Bytes = Bytes.wrap(Array((n >>> 8).toByte, n.toByte))

  private def ascii(s: String): Bytes = Bytes.wrap(s.getBytes(StandardCharsets.US_ASCII))
