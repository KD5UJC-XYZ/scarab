// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import java.util.Arrays
import xyz.kd5ujc.scarab.codec.Bytes
import cats.syntax.either.*
import scala.util.Using
import scala.util.Using.Releasable
import supranational.blst.{BLST_ERROR, P1, P1_Affine, P2, P2_Affine, SecretKey as BlstSecretKey}

/** A voting secret key: a non-zero scalar below the group order. The value never appears in
  * `toString`. Equality is not provided on purpose (compare derived [[VerificationKey]]s).
  *
  * The key keeps its scalar in one array, which [[forget]] zeroes; the key then signs nothing more
  * ([[BlsError.KeyForgotten]]). Each use lends the scalar to blst as a `SecretKey` of the binding,
  * whose storage is a Java `long[]` with no destructor (blst v0.3.17 `bindings/blst.swg:453-475`),
  * and zeroes it when the use ends, on failure too. Uses and the erasure hold this key's monitor,
  * so none returns while another still holds the scalar.
  *
  * What this does not cover: the copies the binding's native code takes of those arrays for a call
  * (`GetLongArrayElements` and `GetByteArrayElements`, the same file `:480-485, 551-557`) and frees
  * without clearing them, what blst itself leaves on the native stack and in registers, copies a
  * moving collector made of an array before it was zeroed, and [[toBytes]], a copy its caller owns.
  */
final class SecretKey private (scalar: Array[Byte]):
  // FUN-2 (d): the scalar is zeroed in place by forget; reads and the erasure hold this monitor
  @SuppressWarnings(Array("org.wartremover.warts.Var"))
  private var forgotten = false

  /** The 32-byte big-endian scalar (the form in a `BlsSigningKey_...` text envelope), zero once the
    * key is forgotten: a copy its caller owns, which nothing erases. The node writes no such file,
    * so no main code calls it.
    */
  def toBytes: Bytes = synchronized(Bytes.fromArray(scalar))

  /** Zero the scalar: the key signs nothing more. A [[duplicate]] is its owner's. */
  def forget(): Unit = synchronized {
    Arrays.fill(scalar, 0.toByte)
    forgotten = true
  }

  def isForgotten: Boolean = synchronized(forgotten)

  /** The same key with a scalar of its own, for another owner to use and to forget. */
  def duplicate: Either[BlsError, SecretKey] = synchronized {
    Either.cond(!forgotten, new SecretKey(scalar.clone()), BlsError.KeyForgotten)
  }

  /** `use` with the key as blst takes it, valid for the call only; an exception of the native
    * library is its [[BlsError.Backend]].
    */
  private[bls] def lent[A](use: BlstSecretKey => A): Either[BlsError, A] = synchronized {
    if forgotten then Left(BlsError.KeyForgotten)
    else
      MinSig.guard(Using.resource(new BlstSecretKey()) { sk =>
        sk.from_bendian(scalar)
        use(sk)
      }(using SecretKey.wiped))
  }

  override def toString: String = "SecretKey(<secret>)"

object SecretKey:
  val size: Int = 32

  /** The order of the prime-order subgroup (r of BLS12-381), big-endian. */
  private val order: Array[Byte] =
    BigInt("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16).toByteArray

  private val zero: Array[Byte] = new Array[Byte](size)

  /** The storage of the binding's key zeroed: `from_bendian` writes the scalar it is given over it.
    */
  private val wiped: Releasable[BlstSecretKey] = _.from_bendian(zero)

  private val erased: Releasable[Array[Byte]] = Arrays.fill(_, 0.toByte)

  /** Key generation exactly as cardano-base: `blst_keygen(ikm = seed, info = "")`. The copy of the
    * seed made for it is zeroed.
    */
  def generate(seed: Seed): Either[BlsError, SecretKey] =
    MinSig
      .guard(Using.resource(new BlstSecretKey()) { sk =>
        Using.resource(seed.bytes.toArray)(sk.keygen(_))(using erased)
        sk.to_bendian()
      }(using wiped))
      .flatMap(owned)

  /** Strict decode of a big-endian scalar: 32 bytes, non-zero, below the group order. */
  def fromBytes(bytes: Bytes): Either[BlsError, SecretKey] =
    owned(bytes.toArray)

  /** [[fromBytes]] of an array its caller owns and erases, of which the key takes a copy. */
  def fromPayload(payload: Array[Byte]): Either[BlsError, SecretKey] = owned(payload.clone())

  /** The key of `scalar`, an array made for it, which is zeroed if it is refused. */
  private def owned(scalar: Array[Byte]): Either[BlsError, SecretKey] =
    val refusal =
      if scalar.length != size then
        Some(BlsError.WrongLength(Operand.SecretKey, size, scalar.length))
      else if Arrays.equals(scalar, zero) || Arrays.compareUnsigned(scalar, order) >= 0 then
        Some(BlsError.InvalidScalar)
      else None
    refusal.foreach(_ => Arrays.fill(scalar, 0.toByte))
    refusal.toLeft(new SecretKey(scalar))

/** A voting verification key: a finite point of G2 on the curve (MinSig). Its encoding is the
  * uncompressed ZCash form, 192 bytes ([[bytes]]: the wire, the ledger state and the key hash,
  * `rawEncodeFixedSized`, cardano-base 3446787a `cardano-crypto-class/src/Cardano/Crypto/DSIGN/
  * BLS12381/Internal.hs:464-469`); the proof-of-possession message is its compressed form, 96 bytes
  * ([[compressed]], `verKeyToCompressedByteString`, `:558-565`). A key is not known to be in the
  * subgroup: decoding does not check it, verification does (`blsCoreVerify`, `:336-358`).
  */
final class VerificationKey private (
    val bytes: Bytes,
    val compressed: Bytes,
    private[bls] val point: P2_Affine
):
  override def equals(that: Any): Boolean = that match
    case o: VerificationKey => bytes == o.bytes
    case _                  => false
  override def hashCode(): Int = bytes.hashCode
  override def toString: String = s"VerificationKey(${bytes.hex})"

object VerificationKey:
  val size: Int = 192

  /** `rawDecodeFixedSized` of `VerKeyDSIGN BLS12381MinSigDSIGN` (cardano-base 0e095885
    * `Internal.hs:471-480`): 192 bytes read by blst's deserialisation, on the curve, not the
    * identity, no subgroup check ([[MinSig.deserializeG2]]). The key keeps the point's own
    * uncompressed encoding, which the reference re-encodes it to.
    */
  def fromBytes(bytes: Bytes): Either[BlsError, VerificationKey] =
    MinSig.deserializeG2(Operand.VerificationKey, bytes).flatMap { p =>
      if p.is_inf() then Left(BlsError.Infinity(Operand.VerificationKey)) else of(p)
    }

  /** `rawDecodeFixedSized` of `VerKeyDSIGN BLS12381MinSigDSIGN` at the cardano-base release 11.2
    * links (c42ce806 `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:394-412`):
    * the compressed form, 96 bytes, a point of the subgroup other than the identity
    * ([[MinSig.decodeG2]]).
    */
  def fromCompressed(bytes: Bytes): Either[BlsError, VerificationKey] =
    MinSig.decodeG2(Operand.VerificationKey, bytes).flatMap { p =>
      if p.is_inf() then Left(BlsError.Infinity(Operand.VerificationKey)) else of(p)
    }

  private[bls] def of(point: P2_Affine): Either[BlsError, VerificationKey] =
    MinSig.guard(
      new VerificationKey(Bytes.wrap(point.serialize()), Bytes.wrap(point.compress()), point)
    )

  def derive(sk: SecretKey): Either[BlsError, VerificationKey] =
    sk.lent(new P2(_).to_affine()).flatMap(of)

/** A signature: a point of G1, 48 bytes compressed (MinSig). [[Signature.fromBytes]] holds it to
  * the subgroup and away from the identity; [[Signature.decoded]], the certificate's reading, does
  * not, and leaves both to verification.
  */
final class Signature private (val bytes: Bytes, private[bls] val point: P1_Affine):
  override def equals(that: Any): Boolean = that match
    case o: Signature => bytes == o.bytes
    case _            => false
  override def hashCode(): Int = bytes.hashCode
  override def toString: String = s"Signature(${bytes.hex})"

object Signature:
  val size: Int = 48

  /** Strict decode. The identity is rejected here (cardano-base rejects it at verify/aggregate: the
    * accepted set of certificates is the same).
    */
  def fromBytes(bytes: Bytes): Either[BlsError, Signature] =
    MinSig.decodeG1(Operand.Signature, bytes).flatMap { p =>
      if p.is_inf() then Left(BlsError.Infinity(Operand.Signature))
      else Right(new Signature(bytes.compact, p))
    }

  /** A signature as the Leios build decodes one inside a Leios certificate: `rawDecodeFixedSized`
    * of `SigDSIGN BLS12381MinSigDSIGN` (cardano-base 3446787a `cardano-crypto-class/src/Cardano/
    * Crypto/DSIGN/BLS12381/Internal.hs:509-517`) decompresses the point, on the curve, and checks
    * neither the subgroup nor the identity: verification refuses a signature outside the subgroup
    * (`blsCoreVerify`, `:336-358`).
    */
  def decoded(bytes: Bytes): Either[BlsError, Signature] =
    MinSig.uncompressG1(Operand.Signature, bytes).map(p => new Signature(bytes.compact, p))

  private[bls] def fromPoint(p: P1_Affine): Either[BlsError, Signature] =
    MinSig.guard(p.compress()).flatMap(raw => fromBytes(Bytes.wrap(raw)))

/** A proof of possession: the signature of the key's compressed encoding under
  * [[MinSig.possessionDst]], a point of G1 on the curve. Its encoding is the uncompressed ZCash
  * form, 96 bytes (`PossessionProofSizeDSIGN`, cardano-base 3446787a `cardano-crypto-class/src/
  * Cardano/Crypto/DSIGN/BLS12381/Internal.hs:581-589, 652-653`).
  */
final class ProofOfPossession private (val bytes: Bytes, private[bls] val point: P1_Affine):
  override def equals(that: Any): Boolean = that match
    case o: ProofOfPossession => bytes == o.bytes
    case _                    => false
  override def hashCode(): Int = bytes.hashCode
  override def toString: String = s"ProofOfPossession(${bytes.hex})"

object ProofOfPossession:
  val size: Int = 96

  /** `rawDecodeFixedSized` of `PossessionProofDSIGN BLS12381MinSigDSIGN` (cardano-base 0e095885
    * `Internal.hs:654-665`): 96 bytes read by blst's deserialisation, on the curve, not the
    * identity, no subgroup check ([[MinSig.deserializeG1]]); kept in the point's own uncompressed
    * encoding.
    */
  def fromBytes(bytes: Bytes): Either[BlsError, ProofOfPossession] =
    MinSig.deserializeG1(Operand.ProofOfPossession, bytes).flatMap { p =>
      if p.is_inf() then Left(BlsError.Infinity(Operand.ProofOfPossession)) else of(p)
    }

  /** `rawDecodeFixedSized` of `PossessionProofDSIGN BLS12381MinSigDSIGN` at the cardano-base
    * release 11.2 links (c42ce806
    * `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs: 558-576`): the compressed
    * form, 48 bytes, a point of the subgroup other than the identity ([[MinSig.decodeG1]]).
    */
  def fromCompressed(bytes: Bytes): Either[BlsError, ProofOfPossession] =
    MinSig.decodeG1(Operand.ProofOfPossession, bytes).flatMap { p =>
      if p.is_inf() then Left(BlsError.Infinity(Operand.ProofOfPossession)) else of(p)
    }

  private[bls] def of(point: P1_Affine): Either[BlsError, ProofOfPossession] =
    MinSig.guard(new ProofOfPossession(Bytes.wrap(point.serialize()), point))

/** BLS12-381 MinSig (keys in G2, signatures in G1) with the IETF "POP" ciphersuite, as
  * cardano-base's `BLS12381MinSigDSIGN` (`Cardano.Crypto.DSIGN.BLS12381.Internal`) and CIP-164.
  *
  * Pure from the caller's side: every function is a total function of its arguments returning a
  * [[BlsError]] on failure. blst is called through jblst (ADR 0025); its handles are used as local
  * accumulators only and never shared; the one that holds a secret scalar is zeroed after each use
  * ([[SecretKey]]). The native code is not audited by this repository and is not guaranteed
  * constant-time in this binding; do not sign with real long-lived keys from this code.
  */
object MinSig:
  /** `BLS_SIG_` + hash-to-curve suite of the signature group (G1) + `_POP_` (RFC draft 06, 4.2.3).
    * Every build signs votes under it: `signDSIGN leiosSignContext` with `leiosSignContext =
    * minSigPoPDST` (cardano-base 242f1ebde4 `cardano-crypto-leios/src/Cardano/Crypto/Leios.hs:
    * 109-110`; `minSigPoPDST`, 12168e4b32 `cardano-crypto-class/src/Cardano/Crypto/DSIGN/
    * BLS12381/Internal.hs:129-130`, no augmentation), and `signDSIGN ()` with the tag fixed inside
    * (`signatureDST`, c1e1ed8d `Internal.hs:261-263, 392-395`), are the same signature.
    */
  val signatureDst: String = "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"

  /** The tag a proof of possession is made and checked under: the IETF `BLS_POP_` tag (`popDST`,
    * cardano-base 3446787a `cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/
    * Internal.hs:280-284`), over the key's compressed encoding (`createPossessionProofDSIGN` /
    * `verifyPossessionProofDSIGN`, `:630-639`): at pool registration (`verifyLeiosPossessionProof`,
    * `Dijkstra/Rules/Pool.hs:240-250`, cardano-ledger cf400247; cardano-crypto-leios 3446787a
    * `Leios.hs:150-155`) and in the CLI's key generation (cardano-keys 6100179a `Leios.hs`).
    *
    * The one place of this format. The non-compat reading of 2026-12-03 (cardano-ledger 16f321e871
    * against CHaP's cardano-crypto-class 2.6.0.0, 12168e4b32) proved possession under the signing
    * tag; rc-2026w49 links cardano-base 3446787a (cardano-node 2570ee81 `cabal.project`), whose tag
    * is `BLS_POP_`, as rc-2026w48's c1e1ed8d was.
    */
  val possessionDst: String = "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"

  /** The only place that turns a native failure (an exception) into a value. */
  private[bls] def guard[A](body: => A): Either[BlsError, A] =
    Either.catchNonFatal(body).leftMap(BlsError.Backend(_))

  /** The point `read` makes of bytes of `operand`. The binding's constructors of a point say that
    * the bytes are none with a `RuntimeException`, of that very class (blst v0.3.17
    * `bindings/blst.swg:543-546, 944-950`). An exception of another class is a failure of the
    * library ([[BlsError.Backend]]) and says nothing of the bytes.
    */
  private[bls] def pointOf[P](operand: Operand)(read: => P): Either[BlsError, P] =
    guard(read).leftMap {
      case BlsError.Backend(cause) if cause.getClass == classOf[RuntimeException] =>
        BlsError.MalformedPoint(operand)
      case other => other
    }

  private def compressed(operand: Operand, bytes: Bytes, size: Int): Either[BlsError, Unit] =
    if bytes.size != size then Left(BlsError.WrongLength(operand, size, bytes.size))
    else if !bytes.headOption.exists(b => (b & 0x80) != 0) then
      Left(BlsError.NotCompressed(operand))
    else Right(())

  private[bls] def decodeG1(operand: Operand, bytes: Bytes): Either[BlsError, P1_Affine] =
    uncompressG1(operand, bytes).flatMap { p =>
      if p.in_group() then Right(p) else Left(BlsError.NotInSubgroup(operand))
    }

  /** `blsUncompress` of G2 (cardano-base c42ce806 `cardano-crypto-class/src/Cardano/Crypto/
    * EllipticCurve/BLS12_381/Internal.hs:949-963`): 96 bytes, blst's `uncompress`, a point of the
    * subgroup (the identity included).
    */
  private[bls] def decodeG2(operand: Operand, bytes: Bytes): Either[BlsError, P2_Affine] =
    compressed(operand, bytes, 96)
      .flatMap(_ => pointOf(operand)(new P2_Affine(bytes.toArray)))
      .flatMap(p => if p.in_group() then Right(p) else Left(BlsError.NotInSubgroup(operand)))

  /** `blsUncompressUnchecked` (cardano-base 3446787a `cardano-crypto-class/src/Cardano/Crypto/
    * EllipticCurve/BLS12_381/Internal.hs:985-996`): 48 bytes, blst's `uncompress`, a point on the
    * curve (the identity included), no subgroup check.
    */
  private[bls] def uncompressG1(operand: Operand, bytes: Bytes): Either[BlsError, P1_Affine] =
    compressed(operand, bytes, 48).flatMap { _ =>
      pointOf(operand)(new P1_Affine(bytes.toArray))
    }

  /** `blsDeserializeUnchecked` (cardano-base 0e095885 `cardano-crypto-class/src/Cardano/Crypto/
    * EllipticCurve/BLS12_381/Internal.hs:1000-1016`) of G1: exactly 96 bytes given to blst's
    * `blst_p1_deserialize`, a point on the curve (the identity included), no subgroup check.
    * ([[deserialize]] says how a compressed form inside the 96 bytes is read.)
    */
  private[bls] def deserializeG1(operand: Operand, bytes: Bytes): Either[BlsError, P1_Affine] =
    deserialize(operand, bytes, 96)(new P1_Affine(_))

  /** `blsDeserializeUnchecked` of G2: exactly 192 bytes given to `blst_p2_deserialize`. */
  private[bls] def deserializeG2(operand: Operand, bytes: Bytes): Either[BlsError, P2_Affine] =
    deserialize(operand, bytes, 192)(new P2_Affine(_))

  /** blst's `deserialize` of a `size` -byte buffer, as cardano-base calls it: the uncompressed form
    * only, the infinity flag only with every other bit clear. A buffer with the compression flag
    * (the first byte's top bit) is refused before blst sees it, as rc-2026w50's cardano-base
    * refuses it (`BLST_BAD_ENCODING`, `Internal.hs:1004-1009`, 0e095885), where blst would
    * uncompress the buffer's first half and ignore the rest (`POINTonE1_Deserialize_Z`,
    * `src/e1.c:328-347`; `POINTonE2_Deserialize_Z`, `src/e2.c:387-406`, blst v0.3.17, which jblst
    * 0.3.18 builds).
    */
  private def deserialize[P](operand: Operand, bytes: Bytes, size: Int)(
      read: Array[Byte] => P
  ): Either[BlsError, P] =
    if bytes.size != size then Left(BlsError.WrongLength(operand, size, bytes.size))
    else
      val raw = bytes.toArray
      if (raw(0) & 0x80) != 0 then Left(BlsError.MalformedPoint(operand))
      else pointOf(operand)(read(raw))

  /** Sign `message` (the raw bytes, no augmentation) under the vote tag. Deterministic. */
  def sign(sk: SecretKey, message: Bytes): Either[BlsError, Signature] =
    signUnder(sk, message, signatureDst).flatMap(Signature.fromPoint)

  /** Sign under an explicit tag. Exists to test that another tag fails; production code uses
    * [[sign]] and [[provePossession]].
    */
  private[bls] def signUnder(
      sk: SecretKey,
      message: Bytes,
      dst: String
  ): Either[BlsError, P1_Affine] =
    // no augmentation: the overload without it, not a null array, which the JNI glue of blst v0.3.17
    // reads (issue 651)
    sk.lent(key => new P1().hash_to(message.toArray, dst).sign_with(key).to_affine())

  def verify(vk: VerificationKey, message: Bytes, sig: Signature): Either[BlsError, Unit] =
    verifyUnder(vk, message, sig.point, signatureDst)

  private[bls] def verifyUnder(
      vk: VerificationKey,
      message: Bytes,
      sig: P1_Affine,
      dst: String
  ): Either[BlsError, Unit] =
    guard(sig.core_verify(vk.point, true, message.toArray, dst)).flatMap { r =>
      if r == BLST_ERROR.BLST_SUCCESS then Right(()) else Left(BlsError.SignatureInvalid)
    }

  /** Proof of possession: sign the key's compressed encoding under [[possessionDst]]
    * (`createPossessionProofDSIGN`, cardano-base 3446787a `BLS12381/Internal.hs:630-634`).
    */
  def provePossession(sk: SecretKey): Either[BlsError, ProofOfPossession] =
    for
      vk <- VerificationKey.derive(sk)
      p <- signUnder(sk, vk.compressed, possessionDst)
      pop <- ProofOfPossession.of(p)
    yield pop

  /** `verifyPossessionProofDSIGN` (cardano-base 3446787a `BLS12381/Internal.hs:635-639`): the proof
    * over the key's compressed encoding under [[possessionDst]], the key and the proof checked to
    * be in the subgroup by blst's `core_verify`. A proof that does not verify is
    * [[BlsError.ProofOfPossessionInvalid]]; a failure of the native library stays
    * [[BlsError.Backend]], which the reference has no counterpart of and a caller must not read as
    * an invalid proof.
    */
  def verifyPossession(vk: VerificationKey, pop: ProofOfPossession): Either[BlsError, Unit] =
    verifyUnder(vk, vk.compressed, pop.point, possessionDst).leftMap {
      case BlsError.SignatureInvalid => BlsError.ProofOfPossessionInvalid
      case other                     => other
    }

  /** Sum of signatures (all over the same message for same-message aggregation). Rejects an empty
    * list and an identity sum, like cardano-base's `aggregateSigsDSIGN`.
    */
  def aggregateSignatures(sigs: Vector[Signature]): Either[BlsError, Signature] = sigs match
    case first +: rest =>
      guard {
        // `add` does not repeat the subgroup check that `aggregate` runs on every call: the
        // operands were validated when decoded.
        rest.foldLeft(first.point.to_jacobian())((acc, s) => acc.add(s.point)).to_affine()
      }.flatMap { p =>
        if p.is_inf() then Left(BlsError.AggregateIsInfinity(Operand.Signature))
        else Signature.fromPoint(p)
      }
    case _ => Left(BlsError.EmptyAggregate)

  /** Sum of verification keys. Only sound after each key's proof of possession was checked
    * (rogue-key defence); [[Committee]] does that once.
    */
  def aggregateKeys(keys: Vector[VerificationKey]): Either[BlsError, VerificationKey] = keys match
    case first +: rest =>
      guard {
        rest.foldLeft(first.point.to_jacobian())((acc, k) => acc.add(k.point)).to_affine()
      }.flatMap { p =>
        // a sum of subgroup points is in the subgroup; only the identity needs rejecting
        if p.is_inf() then Left(BlsError.AggregateIsInfinity(Operand.VerificationKey))
        else VerificationKey.of(p)
      }
    case _ => Left(BlsError.EmptyAggregate)

  /** Same-message aggregate verification: one pairing check against the summed key. */
  def verifyAggregate(
      keys: Vector[VerificationKey],
      message: Bytes,
      aggregate: Signature
  ): Either[BlsError, Unit] =
    aggregateKeys(keys).flatMap(verify(_, message, aggregate))
end MinSig
