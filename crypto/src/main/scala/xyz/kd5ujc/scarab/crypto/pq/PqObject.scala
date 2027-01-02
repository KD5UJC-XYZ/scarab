// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import xyz.kd5ujc.scarab.codec.Bytes

/** What the body of a [[PqObject]] holds (`Kind`, gouroboros 21e6ecb575
  * `pqcrypto/object.go:77-88`).
  */
enum PqKind(val tag: Int):
  case PublicKey extends PqKind(0x01)
  case Signature extends PqKind(0x02)
  case VrfProof extends PqKind(0x03)

object PqKind:
  def fromTag(tag: Int): Option[PqKind] = values.find(_.tag == tag)

/** The least and the greatest size of a body, both inclusive. */
final case class PqBodySize(min: Int, max: Int):
  def holds(size: Int): Boolean = min <= size && size <= max

/** A scheme and parameter set (`AlgID`, gouroboros 21e6ecb575 `pqcrypto/object.go:41-75`):
  * identifiers 0x0001 to 0x0004 are CIP-0206's, those from 0xF000 are the prototype's own. Each has
  * the kinds of object it has and the size of their bodies (`algSpecs`, `object.go:108-141`). The
  * two KES schemes over an ML-DSA-44 leaf, 0xF103 and 0xF104, are gouroboros 30d54e0c51e9's
  * (v0.227.4, `pqcrypto/object.go:63-69, 137-143`).
  */
enum PqAlgorithm(val id: Int):
  case MlDsa44 extends PqAlgorithm(0x0001)
  case MlDsa65 extends PqAlgorithm(0x0002)
  case MlDsa87 extends PqAlgorithm(0x0003)
  case SlhDsaSha2128s extends PqAlgorithm(0x0004)
  case FnDsa512 extends PqAlgorithm(0xf001)
  case Sum6KesFnDsa512 extends PqAlgorithm(0xf101)
  case HashedCompactSum6KesFnDsa512 extends PqAlgorithm(0xf102)
  case Sum6KesMlDsa44 extends PqAlgorithm(0xf103)
  case HashedCompactSum6KesMlDsa44 extends PqAlgorithm(0xf104)
  case LaV128Fs extends PqAlgorithm(0xf202)
  case FnDsa512VoteList extends PqAlgorithm(0xf301)

  /** The size of the body of an object of `kind`, or `None` where the scheme has no such object. */
  def bodySize(kind: PqKind): Option[PqBodySize] =
    def exact(n: Int): Option[PqBodySize] = Some(PqBodySize(n, n))
    this match
      case MlDsa44 =>
        kind match
          case PqKind.PublicKey => exact(1312)
          case PqKind.Signature => exact(2420)
          case PqKind.VrfProof  => None
      case MlDsa65 =>
        kind match
          case PqKind.PublicKey => exact(1952)
          case PqKind.Signature => exact(3309)
          case PqKind.VrfProof  => None
      case MlDsa87 =>
        kind match
          case PqKind.PublicKey => exact(2592)
          case PqKind.Signature => exact(4627)
          case PqKind.VrfProof  => None
      case SlhDsaSha2128s =>
        kind match
          case PqKind.PublicKey => exact(32)
          case PqKind.Signature => exact(7856)
          case PqKind.VrfProof  => None
      case FnDsa512 =>
        kind match
          case PqKind.PublicKey => exact(897)
          case PqKind.Signature => exact(666)
          case PqKind.VrfProof  => None
      case Sum6KesFnDsa512 =>
        kind match
          case PqKind.PublicKey => exact(32)
          case PqKind.Signature => exact(2780)
          case PqKind.VrfProof  => None
      case HashedCompactSum6KesFnDsa512 =>
        kind match
          case PqKind.PublicKey => exact(32)
          case PqKind.Signature => exact(1755)
          case PqKind.VrfProof  => None
      case Sum6KesMlDsa44 =>
        kind match
          case PqKind.PublicKey => exact(32)
          case PqKind.Signature => exact(5364)
          case PqKind.VrfProof  => None
      case HashedCompactSum6KesMlDsa44 =>
        kind match
          case PqKind.PublicKey => exact(32)
          case PqKind.Signature => exact(3924)
          case PqKind.VrfProof  => None
      case LaV128Fs =>
        kind match
          case PqKind.PublicKey => exact(6144)
          case PqKind.Signature => None
          case PqKind.VrfProof  => Some(PqBodySize(1, 24 * 1024))
      case FnDsa512VoteList =>
        kind match
          case PqKind.PublicKey => None
          case PqKind.Signature => Some(PqBodySize(1, 2 << 20))
          case PqKind.VrfProof  => None

  /** Whether the scheme is a KES scheme (`KESSchemeOf`, `pqcrypto/kes.go:27-36`; gouroboros
    * 30d54e0c51e9 `pqcrypto/kes.go:26-39`).
    */
  def isKes: Boolean = this match
    case Sum6KesFnDsa512 | HashedCompactSum6KesFnDsa512 | Sum6KesMlDsa44 |
        HashedCompactSum6KesMlDsa44 =>
      true
    case MlDsa44 | MlDsa65 | MlDsa87 | SlhDsaSha2128s | FnDsa512 | LaV128Fs | FnDsa512VoteList =>
      false

  /** Whether the scheme is the LaV VRF. */
  def isVrf: Boolean = this match
    case LaV128Fs => true
    case MlDsa44 | MlDsa65 | MlDsa87 | SlhDsaSha2128s | FnDsa512 | Sum6KesFnDsa512 |
        HashedCompactSum6KesFnDsa512 | Sum6KesMlDsa44 | HashedCompactSum6KesMlDsa44 |
        FnDsa512VoteList =>
      false

object PqAlgorithm:
  def fromId(id: Int): Option[PqAlgorithm] = values.find(_.id == id)

/** A versioned post-quantum object, `0x01 || algId (u16, big-endian) || kind || body`, as Dingo's
  * prototype carries keys, signatures and VRF proofs (`Decode`, gouroboros 21e6ecb575
  * `pqcrypto/object.go:186-203`). A value exists only for bytes that function accepts: a known
  * identifier, a kind the scheme has and a body of its size. `encoded` is the object as it was
  * read, which is what is hashed and handed to a verifier.
  */
final case class PqObject private (algorithm: PqAlgorithm, kind: PqKind, encoded: Bytes):
  def body: Bytes = encoded.drop(PqObject.HeaderSize)

object PqObject:
  val Version: Int = 0x01
  val HeaderSize: Int = 4

  /** Why bytes are not an object, in the order `Decode` checks (`ErrMalformed`). */
  enum Malformed:
    case ShorterThanHeader(size: Int)
    case UnsupportedVersion(version: Int)
    case UnsupportedIdentifier(id: Int)
    case KindNotOfScheme(algorithm: PqAlgorithm, kind: Int)
    case BodySize(algorithm: PqAlgorithm, kind: PqKind, actual: Int, expected: PqBodySize)

    /** `DecodeAs` (`object.go:206-215`): an object of another kind than the one asked for. */
    case OtherKind(actual: PqKind, expected: PqKind)

  def parse(bytes: Bytes): Either[Malformed, PqObject] =
    for
      header <- bytes
        .bigEndian(0, HeaderSize)
        .toRight(Malformed.ShorterThanHeader(bytes.size))
      version = (header >>> 24).toInt & 0xff
      id = (header >>> 8).toInt & 0xffff
      tag = header.toInt & 0xff
      _ <- Either.cond(version == Version, (), Malformed.UnsupportedVersion(version))
      algorithm <- PqAlgorithm.fromId(id).toRight(Malformed.UnsupportedIdentifier(id))
      kind <- PqKind.fromTag(tag).toRight(Malformed.KindNotOfScheme(algorithm, tag))
      expected <- algorithm.bodySize(kind).toRight(Malformed.KindNotOfScheme(algorithm, tag))
      actual = bytes.size - HeaderSize
      _ <- Either.cond(
        expected.holds(actual),
        (),
        Malformed.BodySize(algorithm, kind, actual, expected)
      )
    yield new PqObject(algorithm, kind, bytes)

  /** `Encode` (gouroboros bf8e7766 `pqcrypto/object.go:185-195`): the header of version 1, the
    * scheme's identifier and the kind, then `body`, which must be of the size the scheme gives that
    * kind.
    */
  def of(algorithm: PqAlgorithm, kind: PqKind, body: Bytes): Either[Malformed, PqObject] =
    val header = Array[Byte](
      Version.toByte,
      (algorithm.id >>> 8).toByte,
      algorithm.id.toByte,
      kind.tag.toByte
    )
    parseAs(Bytes.wrap(header) ++ body, kind)

  /** `DecodeAs`: [[parse]], and the object must be of `kind`. */
  def parseAs(bytes: Bytes, kind: PqKind): Either[Malformed, PqObject] =
    parse(bytes).flatMap(o => Either.cond(o.kind == kind, o, Malformed.OtherKind(o.kind, kind)))

  /** The object `bytes` are when they are the verification key of a signature scheme
    * (`IsSignaturePublicKeyObject`, `pqcrypto/config.go:118-121`): a key of any scheme but the VRF.
    */
  def signaturePublicKey(bytes: Bytes): Option[PqObject] =
    parseAs(bytes, PqKind.PublicKey).toOption.filterNot(_.algorithm.isVrf)

  /** The object `bytes` are when they are a signature that is not a KES signature
    * (`IsSignatureObject`, `pqcrypto/config.go:106-113`).
    */
  def signature(bytes: Bytes): Option[PqObject] =
    parseAs(bytes, PqKind.Signature).toOption.filterNot(_.algorithm.isKes)

  /** The object `bytes` are when they are a KES signature (`IsKESSignatureObject`,
    * `pqcrypto/kes.go:55-62`).
    */
  def kesSignature(bytes: Bytes): Option[PqObject] =
    parseAs(bytes, PqKind.Signature).toOption.filter(_.algorithm.isKes)

  /** The object `bytes` are when they are a LaV verification key (`isLaVKeyObject`, gouroboros
    * 21e6ecb575 `ledger/babbage/babbage.go:418-421`).
    */
  def vrfPublicKey(bytes: Bytes): Option[PqObject] =
    parseAs(bytes, PqKind.PublicKey).toOption.filter(_.algorithm.isVrf)

  /** The object `bytes` are when they are a LaV proof (`isLaVProofObject`, `babbage.go:423-426`).
    */
  def vrfProof(bytes: Bytes): Option[PqObject] =
    parseAs(bytes, PqKind.VrfProof).toOption.filter(_.algorithm.isVrf)
