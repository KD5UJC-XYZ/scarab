// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import cats.{Eq, Show}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject}

/** The scheme a network's Leios votes are signed with, chosen once, from its genesis: BLS12-381
  * MinSig, as the reference signs them (CIP-0164), or FN-DSA-512, as Dingo's post-quantum prototype
  * signs them where its Shelley genesis sets `pqCrypto.leiosVotes` to `"fn-dsa-512"` (dingo 679bebd
  * `config/cardano/pq.go:74-101`, `ledger/leios/pq.go:30-39`). The second has no reference: it is
  * the prototype's, followed as Dingo writes it.
  */
enum VoteScheme derives CanEqual:
  case Bls
  case FnDsa512

/** An FN-DSA-512 voting key as a pool registers it: the CIP-0206 object of the public key, version
  * 1, identifier 0xF001 and kind 1, a key of 897 bytes, 901 in all (gouroboros bf8e7766
  * `pqcrypto/object.go:52-54, 133-135`; dingo 679bebd `ledger/leios/pq.go:80-87`).
  */
opaque type FnDsaVoteKey = PqObject

object FnDsaVoteKey:
  /** The key of an object that is an FN-DSA-512 public key. */
  def fromObject(o: PqObject): Option[FnDsaVoteKey] =
    Option.when(o.algorithm == PqAlgorithm.FnDsa512 && o.kind == PqKind.PublicKey)(o)

  /** The key of the bytes of an FN-DSA-512 public key object. */
  def fromBytes(bytes: Bytes): Option[FnDsaVoteKey] =
    PqObject.parseAs(bytes, PqKind.PublicKey).toOption.flatMap(fromObject)

  extension (k: FnDsaVoteKey)
    /** The object's bytes, as registered and as verification reads them. */
    def bytes: Bytes = k.encoded

  /** Two keys are one when their objects' bytes are. */
  given Eq[FnDsaVoteKey] = Eq.instance((a, b) => a.encoded.equals(b.encoded))

  /** A key renders as its object's bytes in hex. */
  given Show[FnDsaVoteKey] = Show.show(_.encoded.hex)

/** The signature of a vote as the wire carries it: 48 bytes of a BLS12-381 point, or a CIP-0206
  * signature object, as gouroboros bf8e7766 decodes a vote's signature (`ValidateLeiosSignature`,
  * `ledger/common/leios.go:320-333`: a signature object of any scheme but a KES one, or 48 bytes).
  * Which one a network takes is decided where the vote is verified, against its seat's key.
  */
enum VoteSignature derives CanEqual:
  case Bls(signature: Signature)
  case Pq(signature: PqObject)

  def bytes: Bytes = this match
    case Bls(s) => s.bytes
    case Pq(o)  => o.encoded

object VoteSignature:
  /** The signature of the bytes a vote or a certificate carries: 48 bytes read as the Leios build
    * reads a BLS signature ([[Signature.decoded]]), else a signature object that is no KES
    * signature ([[PqObject.signature]]). Anything else is the BLS reading's refusal, as before the
    * objects were read.
    */
  def decoded(bytes: Bytes): Either[BlsError, VoteSignature] =
    if bytes.size == Signature.size then Signature.decoded(bytes).map(Bls(_))
    else PqObject.signature(bytes).fold(Signature.decoded(bytes).map(Bls(_)))(o => Right(Pq(o)))

/** The signature of a certificate: the aggregate of a BLS committee's votes, or the vote list of an
  * FN-DSA-512 committee, a signature object whose body [[FnDsaVotes.entries]] reads where the
  * certificate is verified, as Dingo reads it there (`decodePQVoteList`, dingo 679bebd
  * `ledger/leios/pq.go:285-355`). The wire form is that of a vote's signature ([[VoteSignature]]).
  */
enum CertificateSignature derives CanEqual:
  case Bls(signature: Signature)
  case Pq(signature: PqObject)

  def bytes: Bytes = this match
    case Bls(s) => s.bytes
    case Pq(o)  => o.encoded

object CertificateSignature:
  /** The certificate's signature of its bytes, read as a vote's ([[VoteSignature.decoded]]). */
  def decoded(bytes: Bytes): Either[BlsError, CertificateSignature] =
    VoteSignature.decoded(bytes).map {
      case VoteSignature.Bls(s) => Bls(s)
      case VoteSignature.Pq(o)  => Pq(o)
    }

/** Why the vote list of an FN-DSA-512 certificate is refused, in the order Dingo finds out
  * (`decodePQVoteList`, dingo 679bebd `ledger/leios/pq.go:289-355`).
  */
enum VoteListFault derives CanEqual:
  /** The signature is not a vote list: BLS bytes, or an object of another scheme (`:294-300`). */
  case NotAVoteList

  /** Fewer than four bytes remain for an entry's head (`:304-306`). */
  case TruncatedEntry

  /** An entry's signature length is zero or runs past the list's end (`:310-316`). */
  case SignatureLength(voter: Int, size: Int)

  /** An entry names a voter outside the committee (`:317-323`). */
  case VoterOutOfRange(voter: Int)

  /** An entry's voter is not above the one before it (`:324-329`). */
  case NotAscending(voter: Int)

  /** The bitfield sets another number of seats than the list has entries (`:333-345`). */
  case CountMismatch(set: Int, listed: Int)

  /** A listed voter whose bit the bitfield does not set (`:346-353`). */
  case NotSigned(voter: Int)
