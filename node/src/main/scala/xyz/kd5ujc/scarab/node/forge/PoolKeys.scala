// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.syntax.all.*
import java.nio.file.Path
import java.util.Arrays
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.crypto.kes.KesSigningKey
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.crypto.pq.{PqCrypto, PqKesKey, PqObject, PqShim, PqVerifier, PqVrfKey}
import xyz.kd5ujc.scarab.crypto.pq.jvm.{FnDsaLeafSigner, JvmKesKey, JvmVerifier, JvmVrfKey}
import xyz.kd5ujc.scarab.crypto.secret.{KeyText, Public}
import xyz.kd5ujc.scarab.crypto.vrf.VrfSigningKey
import xyz.kd5ujc.scarab.ledger.{ForgeError, ForgeKeyProblem, Header, KeyShape, OCertRules}

/** How a block producer's key files are read and its certificate checked, in the cryptography of
  * the network: the signing side of what [[xyz.kd5ujc.scarab.ledger.Verdicts]] is for verification,
  * chosen once with it from the genesis ([[xyz.kd5ujc.scarab.ledger.GenesisPqCrypto]]). The keys it
  * returns sign and evolve in their own scheme ([[KesSigningKey]], [[VrfSigningKey]]), so the
  * forger, the key rotation and the write-back of the evolved key are the same code on either
  * network.
  */
trait PoolKeys:
  /** The VRF signing key of the file `file`. */
  def vrfSigningKey(file: Path): Either[ForgeError, VrfSigningKey]

  /** The KES signing key of the envelope `source` gives, named `file`, at the period the envelope
    * says: none if its bytes cannot be read.
    */
  def kesSigningKeyRead(
      file: String,
      source: KeyText.Source
  ): Either[Throwable, Either[ForgeError, KesSigningKey]]

  /** Whether the signing key file `file` may be read at all, by what the network's node asks of
    * such a file before it reads it.
    */
  def admitted(file: Path): Either[ForgeError, Unit]

  /** The KES signing key of the file `file`, where the file is [[admitted]]. */
  final def kesSigningKey(file: Path): Either[ForgeError, KesSigningKey] =
    admitted(file) *> kesSigningKeyRead(file.toString, KeyText.file(file))
      .leftMap(KeyFiles.unreadable(file.toString))
      .flatten

  /** How the leader schedule of a VRF key of this network is walked on a machine of `processors`
    * processors.
    */
  def scheduleWalk(processors: Int): LeaderSchedule.Walk

  /** The operational certificate of an envelope's text and the cold verification key beside it. */
  def opCert(file: String, text: String): Either[ForgeError, (Header.OpCert, Bytes)]

  /** Whether `coldVkey` signed `opCert`. */
  def certified(coldVkey: Bytes, opCert: Header.OpCert): Either[ForgeError, Unit]

object PoolKeys:
  /** The keys `cardano-cli` writes, of a network without the post-quantum setting. */
  object Classical extends PoolKeys:
    def vrfSigningKey(file: Path): Either[ForgeError, VrfSigningKey] = KeyFiles.vrfSigningKey(file)

    /** The reference checks the VRF key's permissions once, at start ([[KeyGuard.permissions]]),
      * and no file's at a read.
      */
    def admitted(file: Path): Either[ForgeError, Unit] = Right(())

    def scheduleWalk(processors: Int): LeaderSchedule.Walk = LeaderSchedule.Walk.Paced

    def kesSigningKeyRead(
        file: String,
        source: KeyText.Source
    ): Either[Throwable, Either[ForgeError, KesSigningKey]] =
      KeyFiles.kesSigningKeyRead(file, source)

    def opCert(file: String, text: String): Either[ForgeError, (Header.OpCert, Bytes)] =
      KeyFiles.opCert(file, text)

    def certified(coldVkey: Bytes, opCert: Header.OpCert): Either[ForgeError, Unit] =
      opCert.signature
        .toRight(ForgeError.CertificateSignatureRejected)
        .flatMap(sigma =>
          OperationalCertificate
            .verify(coldVkey, opCert.hotVkey, opCert.sequence, opCert.kesPeriod, sigma)
            .leftMap(ForgeError.CertificateFailure(_))
        )
        .flatMap(verdict =>
          Either.cond(
            verdict == OperationalCertificate.Result.OperationalCertificateSignatureVerified,
            (),
            ForgeError.CertificateSignatureRejected
          )
        )

  /** The envelope type of a post-quantum operational certificate (`pqOpCertFileType`, dingo 6153434
    * `ledger/forging/pq_keys.go:37-41`).
    */
  val PostQuantumOpCertType = "NodeOperationalCertificatePQ_EXPERIMENTAL"

  /** Which implementation a post-quantum pool's VRF key evaluates and proves with. */
  enum VrfProver:
    /** The library's ([[PqVrfKey]]) of `network`, which has no output without its proof. */
    case Library(network: PqShim.Network)

    /** The JVM's ([[JvmVrfKey]]), with the setup and the counters of `jvm`: an output alone for a
      * slot it does not lead.
      */
    case Jvm(jvm: JvmVerifier)

  /** Which implementation a post-quantum pool's KES key signs and evolves with: either reads the
    * same key file, holds the same data at every period and writes the same file back.
    */
  enum KesSigner:
    /** The library's ([[PqKesKey]]) of `network`: the key's tree and its leaf. */
    case Library(network: PqShim.Network)

    /** The JVM's tree ([[JvmKesKey]]) over the leaf of the network's scheme, which is `leaf` for
      * FN-DSA-512 and the JVM's for ML-DSA-44, counted with the calls of `jvm`.
      */
    case Jvm(jvm: JvmVerifier, leaf: FnDsaLeafSigner)

  /** The keys Dingo's prototype writes (bursa 8421712 `pq.go`), of a network whose post-quantum
    * setting is `setting`, read as `loadPQCredentialsFromFiles` reads them (dingo 6153434
    * `ledger/forging/pq_keys.go:137-214`): the VRF key is a seed whose key object the network's
    * setup derives, evaluated and proved by `prover`, the KES key is a key of the network's scheme
    * at the period its file says, signing with `signer`, and the operational certificate is checked
    * by `verifier`.
    *
    * The KES key file's CBOR is an array, which the reader of [[KeyText]] does not take, so its
    * text and its decoded bytes pass through values that nothing erases, unlike a classical key's.
    */
  final class PostQuantum(
      setting: PqCrypto.Enabled,
      verifier: PqVerifier,
      prover: VrfProver,
      signer: KesSigner
  ) extends PoolKeys:
    /** The keys of the library of `network`, which checks the certificate, proves and signs. */
    def this(network: PqShim.Network, setting: PqCrypto.Enabled) =
      this(setting, network, VrfProver.Library(network), KesSigner.Library(network))

    /** The keys of the library of `network` but the VRF key, which `prover` proves with. */
    def this(network: PqShim.Network, setting: PqCrypto.Enabled, prover: VrfProver) =
      this(setting, network, prover, KesSigner.Library(network))

    def admitted(file: Path): Either[ForgeError, Unit] = KeyFilePermissions.ownerOnly(file)

    /** A LaV evaluation is a proof: every processor but one decides chunks, as Dingo's schedule
      * evaluates its slots on as many goroutines as it has processors (dingo 6153434
      * `ledger/leader/schedule.go:485`).
      */
    def scheduleWalk(processors: Int): LeaderSchedule.Walk =
      LeaderSchedule.Walk.Eager((processors - 1).max(1))

    def vrfSigningKey(file: Path): Either[ForgeError, VrfSigningKey] =
      prover match
        case VrfProver.Library(network) => vrfKeyRead(file, PqVrfKey.fromSeed(network, _))
        case VrfProver.Jvm(jvm)         => vrfKeyRead(file, JvmVrfKey.fromSeed(jvm, _))

    private def vrfKeyRead[K <: VrfSigningKey: Public](
        file: Path,
        fromSeed: Array[Byte] => Either[PqVrfKey.Failure, K]
    ): Either[ForgeError, VrfSigningKey] =
      val name = file.toString
      def failed(e: PqVrfKey.Failure): ForgeError = ForgeError.KeyFile(name, ForgeKeyProblem.Vrf(e))
      admitted(file) *> KeyFiles
        .keyRead(name, KeyText.file(file), PqVrfKey.EnvelopeType)(
          fromSeed,
          failed,
          text =>
            for
              raw <- KeyFiles.expect(name, text, PqVrfKey.EnvelopeType)
              seed <- KeyFiles.byteString(name, raw)
              key <- fromSeed(seed.toArray).leftMap(failed)
            yield key
        )
        .leftMap(KeyFiles.unreadable(name))
        .flatten

    def kesSigningKeyRead(
        file: String,
        source: KeyText.Source
    ): Either[Throwable, Either[ForgeError, KesSigningKey]] =
      signer match
        case KesSigner.Library(network) =>
          kesKeyRead(file, source, PqKesKey.stored(network, setting.kes, _, _))
        case KesSigner.Jvm(jvm, leaf) =>
          kesKeyRead(file, source, JvmKesKey.stored(jvm.calls, leaf, setting.kes, _, _))

    private def kesKeyRead[K <: KesSigningKey: Public](
        file: String,
        source: KeyText.Source,
        made: (BigInt, Array[Byte]) => Either[PqKesKey.Failure, K]
    ): Either[Throwable, Either[ForgeError, KesSigningKey]] =
      def bad(reason: ForgeKeyProblem) = ForgeError.KeyFile(file, reason)
      def stored(text: String): Either[ForgeError, K] =
        for
          raw <- KeyFiles.expect(file, text, PqKesKey.EnvelopeType)
          root <- Cbor.decode(raw).leftMap(e => bad(ForgeKeyProblem.Cbor(e)))
          fields <- root.value match
            case Value.Arr(Vector(period, data)) =>
              (period.value, data.value) match
                case (Value.UInt(at), Value.ByteString(bytes)) => Right((at, bytes))
                case _ => Left(bad(ForgeKeyProblem.KesKeyFields(KeyShape.of(root.value))))
            case _ => Left(bad(ForgeKeyProblem.KesKeyFields(KeyShape.of(root.value))))
          data = fields._2.toArray
          key = made(fields._1, data)
          _ = Arrays.fill(data, 0.toByte)
          read <- key.leftMap(ForgeError.KesKey(file, _))
        yield read
      // an envelope whose CBOR is a byte string, the classical layout, holds no `[period, data]`
      KeyFiles.keyRead[Int, K](file, source, PqKesKey.EnvelopeType)(
        payload => Left(payload.length),
        _ => bad(ForgeKeyProblem.KesKeyFields(KeyShape.of(Value.ByteString(Bytes.empty)))),
        stored
      )

    /** `[[hot vkey, counter, period, cold signature object], cold vkey object]` (`pqOpCertPayload`,
      * `pq_keys.go:48-59`).
      */
    def opCert(file: String, text: String): Either[ForgeError, (Header.OpCert, Bytes)] =
      def bad(reason: ForgeKeyProblem) = ForgeError.KeyFile(file, reason)
      def obj(v: Value, parsed: Bytes => Option[PqObject]): Either[ForgeError, Bytes] =
        v match
          case Value.ByteString(b) if parsed(b).isDefined => Right(b)
          case _ => Left(bad(ForgeKeyProblem.NotTheObject(KeyShape.of(v))))
      for
        raw <- KeyFiles.expect(file, text, PostQuantumOpCertType)
        root <- Cbor.decode(raw).leftMap(e => bad(ForgeKeyProblem.Cbor(e)))
        outer <- root.value match
          case Value.Arr(xs) if xs.sizeIs == 2 => Right(xs)
          case _ => Left(bad(ForgeKeyProblem.CertificateEnvelope(KeyShape.of(root.value))))
        parts <- outer(0).value match
          case Value.Arr(xs) if xs.sizeIs == 4 => Right(xs)
          case _ => Left(bad(ForgeKeyProblem.CertificateFields(KeyShape.of(outer(0).value))))
        hot <- KeyFiles.fixed(parts(0).value, 32, bad)
        sequence <- KeyFiles.uint(parts(1).value, bad)
        period <- KeyFiles.uint(parts(2).value, bad)
        sigma <- obj(parts(3).value, PqObject.signature)
        cold <- obj(outer(1).value, PqObject.signaturePublicKey)
      yield (Header.OpCert(hot, sequence, period, sigma), cold)

    /** `verifyOpCertSignaturePQ` (gouroboros 21e6ecb575 `ledger/verify_opcert.go:192-226`), the
      * check a header of this pool gets.
      */
    def certified(coldVkey: Bytes, opCert: Header.OpCert): Either[ForgeError, Unit] =
      opCert.signature
        .toRight(ForgeError.CertificateSignatureRejected)
        .flatMap(sigma =>
          verifier
            .verifyObject(coldVkey, OCertRules.postQuantumSignable(opCert), sigma)
            .leftMap(ForgeError.CertificateLibraryFailure(_))
        )
        .flatMap(Either.cond(_, (), ForgeError.CertificateSignatureRejected))
