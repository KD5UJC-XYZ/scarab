// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
import xyz.kd5ujc.scarab.ledger.Header
import xyz.kd5ujc.scarab.crypto.opcert.OperationalCertificate
import xyz.kd5ujc.scarab.crypto.pq.{PqKesScheme, PqObject, PqRefused, PqShim, PqVerifier}

/** Why an operational certificate (or its KES signature) is rejected. */
enum OCertError:
  case KesPeriodOutsideWindow(period: BigInt, start: BigInt, evolutions: BigInt)
  case KesFailure(cause: Sum6Kes.Failure)
  case KesSignatureRejected
  case OpCertFailure(cause: OperationalCertificate.Failure)
  case OpCertSignatureRejected
  case NoCounter(issuer: Bytes)
  case CounterTooSmall(current: BigInt, got: BigInt)
  case CounterOutOfRange(current: BigInt, got: BigInt)

  /** On a network of Dingo's post-quantum prototype: the hot key is not 32 bytes. */
  case HotKeyLength(actual: Int)

  /** On such a network: the cold key and the certificate's signature are refused. */
  case OpCertPostQuantum(cause: PqRefused)

  /** On such a network: the KES signature is refused. */
  case KesPostQuantum(cause: PqRefused)

  /** On such a network: a byte string of the header that must be definite is chunked. */
  case ChunkedString(field: LeiosHeader.DefiniteString)

  def message: String = this match
    case KesPeriodOutsideWindow(p, s, e) =>
      s"KES period $p outside opcert window [$s, ${s + e})"
    case KesFailure(e)           => e.toString
    case KesSignatureRejected    => "KES signature rejected"
    case OpCertFailure(e)        => e.message
    case OpCertSignatureRejected => "opcert signature rejected"
    case NoCounter(i) => s"no opcert counter for issuer ${i.hex} (not a pool or genesis delegate)"
    case CounterTooSmall(m, n)   => s"opcert counter $n below current $m"
    case CounterOutOfRange(m, n) => s"opcert counter $n not in [$m, ${m + 1}]"
    case HotKeyLength(n)         => s"KES hot key of $n bytes, not 32"
    case OpCertPostQuantum(e)    => s"opcert signature refused on a post-quantum network: $e"
    case KesPostQuantum(e)       => s"KES signature refused on a post-quantum network: $e"
    case ChunkedString(f) => s"the header's $f is a chunked byte string on a post-quantum network"

/** The OCERT rule shared by TPraos and Praos headers. */
object OCertRules:
  extension [A](result: Either[OCertError | ProviderDefect, A])
    /** The refusal as the enclosing rule's, a provider defect as itself. */
    def refusedAs[E](refusal: OCertError => E): Either[E | ProviderDefect, A] = result match
      case Right(a)                => Right(a)
      case Left(e: OCertError)     => Left(refusal(e))
      case Left(d: ProviderDefect) => Left(d)

  /** KES period window, the cold-key signature over the hot key, and the hot-key KES signature over
    * the header body, in this order (ouroboros-consensus 82ecba32 `Protocol/Praos.hs` 637–640;
    * cardano-ledger f649f975 `cardano-protocol-tpraos` `Rules/OCert.hs` 98–99). A verifier that
    * fails is a [[ProviderDefect]], never a refusal of the header.
    */
  def verifySignatures(
      header: Header.Shelley,
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt
  ): Either[OCertError | ProviderDefect, Unit] =
    verifySignaturesWith(
      header,
      slotsPerKesPeriod,
      maxKesEvolutions,
      Sum6Kes.verify,
      OperationalCertificate.verify
    )

  /** [[verifySignatures]] over the given verifiers, so a test can inject a failing provider. */
  private[ledger] def verifySignaturesWith(
      header: Header.Shelley,
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt,
      kesVerifier: (Bytes, Int, Bytes, Bytes) => Either[Sum6Kes.Failure, Sum6Kes.Result],
      certVerifier: (
          Bytes,
          Bytes,
          BigInt,
          BigInt,
          Bytes
      ) => Either[OperationalCertificate.Failure, OperationalCertificate.Result]
  ): Either[OCertError | ProviderDefect, Unit] =
    val start = header.opCert.kesPeriod
    for
      relative <- kesWindow(header, slotsPerKesPeriod, maxKesEvolutions)
      oc <- ProviderDefect.opCert(
        certVerifier(
          header.issuerVkey,
          header.opCert.hotVkey,
          header.opCert.sequence,
          start,
          header.opCert.sigma
        )
      )(OCertError.OpCertFailure(_))
      _ <- Either.cond(
        oc == OperationalCertificate.Result.OperationalCertificateSignatureVerified,
        (),
        OCertError.OpCertSignatureRejected
      )
      // The deployed reference selects leaf 63 for every larger relative period: Sum.hs:190-197,
      // Single.hs:104-106 at cardano-base 060819b5; its binary omits the leaf assertion.
      // This preserves that branch selection without narrowing the original period modulo 2^32.
      kes <- ProviderDefect.kes(
        kesVerifier(
          header.opCert.hotVkey,
          relative.min(BigInt(63)).toInt,
          header.signable,
          header.kesSignature
        )
      )(OCertError.KesFailure(_))
      _ <- Either.cond(
        kes == Sum6Kes.Result.SuppliedMessageSignatureVerified,
        (),
        OCertError.KesSignatureRejected
      )
    yield ()

  /** The KES period of the header's slot relative to the certificate's start, inside the
    * certificate's window.
    */
  private def kesWindow(
      header: Header.Shelley,
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt
  ): Either[OCertError, BigInt] =
    val kesPeriod = header.slot / slotsPerKesPeriod
    val start = header.opCert.kesPeriod
    // f649f975 TPraos/Rules/OCert.hs:84-90 refuses a Word64 end that wraps below start.
    val end = start + maxKesEvolutions
    Either.cond(
      start <= kesPeriod && end.bitLength <= 64 && kesPeriod < end,
      kesPeriod - start,
      OCertError.KesPeriodOutsideWindow(kesPeriod, start, maxKesEvolutions)
    )

  private def word64(n: BigInt): Bytes =
    Bytes.fromArray(Array.tabulate[Byte](8)(i => ((n >> (8 * (7 - i))) & 255).toByte))

  /** What the cold key of a post-quantum certificate signs: `hot key || counter || start period`
    * (`OpCertSignableBytes`, gouroboros ab1345fcdf `ledger/common/opcert.go:29-39`).
    */
  def postQuantumSignable(cert: Header.OpCert): Bytes =
    cert.hotVkey ++ word64(cert.sequence) ++ word64(cert.kesPeriod)

  /** [[verifySignatures]] on a network of Dingo's post-quantum prototype, the window first as
    * there. The cold key and the certificate's signature are objects of one signature scheme, over
    * `hot key || counter || start period` (`verifyOpCertSignaturePQ`, gouroboros ab1345fcdf
    * `ledger/verify_opcert.go:192-226`; `OpCertSignableBytes`, `ledger/common/opcert.go:29-39`).
    * The KES signature is an object of the network's scheme `kes` and no other, over the header
    * body as received, at the period relative to the certificate's start, which is not capped at
    * the last leaf, under the 32-byte hot key (`verifyKesComponentsPQ`,
    * `ledger/verify_kes.go:182-213`). A classical value is refused, and so is a header with one of
    * the strings that prototype's decoder takes definite only written in chunks
    * ([[LeiosHeader.chunkedStrings]]), which the reader here takes on every network.
    */
  def verifyPostQuantum(verifier: PqVerifier, kes: PqKesScheme)(
      header: Header.Shelley,
      slotsPerKesPeriod: BigInt,
      maxKesEvolutions: BigInt
  ): Either[OCertError | ProviderDefect, Unit] =
    val cert = header.opCert
    def verdict(refused: PqRefused => OCertError)(
        answer: Either[PqShim.Failure, Boolean]
    ): Either[OCertError | ProviderDefect, Unit] =
      ProviderDefect.postQuantum(answer) match
        case Left(defect)     => Left(defect)
        case Right(Left(e))   => Left(refused(e))
        case Right(Right(())) => Right(())
    for
      relative <- kesWindow(header, slotsPerKesPeriod, maxKesEvolutions)
      _ <- LeiosHeader
        .chunkedStrings(header.raw)
        .headOption
        .map(OCertError.ChunkedString(_))
        .toLeft(())
      _ <- Either.cond(
        cert.hotVkey.size == Sum6HotKeySize,
        (),
        OCertError.HotKeyLength(cert.hotVkey.size)
      )
      _ <- PqObject
        .signaturePublicKey(header.issuerVkey)
        .zip(PqObject.signature(cert.sigma))
        .toRight(OCertError.OpCertPostQuantum(PqRefused.NotTheObject))
      _ <- verdict(OCertError.OpCertPostQuantum(_))(
        verifier.verifyObject(
          header.issuerVkey,
          postQuantumSignable(cert),
          cert.sigma
        )
      )
      _ <- PqObject
        .kesSignature(header.kesSignature)
        .filter(_.algorithm == kes.algorithm)
        .toRight(OCertError.KesPostQuantum(PqRefused.NotTheObject))
      _ <- verdict(OCertError.KesPostQuantum(_))(
        verifier.kesVerifyObject(
          cert.hotVkey,
          relative.toLong,
          header.signable,
          header.kesSignature
        )
      )
    yield ()

  /** `kes.PublicKeySize` (gouroboros ab1345fcdf `kes/kes.go`), the root of either Sum6KES. */
  private val Sum6HotKeySize = 32

  /** The counters are `Word64` in the reference, and Praos computes `m + 1` in that type
    * (ouroboros-consensus 82ecba32 `Ouroboros/Consensus/Protocol/Praos.hs` lines 646-647): the
    * successor of the largest counter wraps to 0.
    */
  private val Word64Modulus = BigInt(1) << 64

  /** The issue-number rule. `current` is the counter the issuer has, if any. `known`: the issuer
    * may start a counter at 0 (a registered pool or a genesis delegate). `bounded`: Praos also
    * rejects `n > m + 1`, with `m + 1` in `Word64` arithmetic ([[Word64Modulus]]), so no counter
    * follows `2^64 - 1`; TPraos only `n < m`.
    */
  def checkCounter(
      current: Option[BigInt],
      issuer: Bytes,
      sequence: BigInt,
      known: Boolean,
      bounded: Boolean
  ): Either[OCertError, Unit] =
    current.orElse(Option.when(known)(BigInt(0))) match
      case None => Left(OCertError.NoCounter(issuer))
      case Some(m) =>
        if bounded && (sequence < m || sequence > (m + 1).mod(Word64Modulus)) then
          Left(OCertError.CounterOutOfRange(m, sequence))
        else if sequence < m then Left(OCertError.CounterTooSmall(m, sequence))
        else Right(())
