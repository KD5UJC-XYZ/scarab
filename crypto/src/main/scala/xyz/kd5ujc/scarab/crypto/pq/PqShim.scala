// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import java.lang.foreign.{
  Arena,
  FunctionDescriptor,
  Linker,
  MemorySegment,
  SymbolLookup,
  ValueLayout
}
import java.lang.invoke.MethodHandle
import java.nio.file.{Files, Path}
import cats.effect.kernel.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import scala.jdk.OptionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b

/** The verifications of Dingo's post-quantum prototype that the rules ask for: gouroboros
  * ab1345fcdf's `pqcrypto.VerifyObject` (`pqcrypto/sign.go:92-110`), `pqcrypto.KESVerifyObject`
  * (`pqcrypto/kes.go:81-92`) and `VRFParams.Verify` (`pqcrypto/vrf.go:66-96`). `Right(false)` is a
  * well-formed input that does not verify; `Left(Failure.Malformed)` is an input those functions
  * return an error for; any other `Left` is a failure of the library, with no verdict.
  */
trait PqVerifier:
  /** Whether the signature object `signature` is valid for `message` under the key object `key`, of
    * any signature scheme, the two of one scheme.
    */
  def verifyObject(key: Bytes, message: Bytes, signature: Bytes): Either[PqShim.Failure, Boolean]

  /** Whether the KES signature object `signature` is valid for `message` at `period`, the evolution
    * relative to the operational certificate's start, under the raw 32-byte root key `root`.
    */
  def kesVerifyObject(
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[PqShim.Failure, Boolean]

  /** Whether the LaV proof object `proof` shows `output` (128 bytes) to be the VRF's value on
    * `message` under the key object `key`, with the public setup of `setup`.
    */
  def vrfVerify(
      setup: VrfParamsSeed,
      key: Bytes,
      message: Bytes,
      output: Bytes,
      proof: Bytes
  ): Either[PqShim.Failure, Boolean]

/** The library `native/pqshim` builds (Go, `-buildmode=c-shared`) over gouroboros's `pqcrypto`,
  * called through the JDK's foreign function API. A value exists only for a library that was found,
  * has every function at the expected ABI version and passed its known answers ([[PqShim.load]]).
  * Each call copies its arguments into memory of its own, freed when it returns.
  */
final class PqShim private (handles: PqShim.Handles) extends PqVerifier:
  import PqShim.{Failure, Sizes}

  private def in(arena: Arena, bytes: Bytes): MemorySegment =
    val segment = arena.allocate(math.max(1, bytes.size).toLong)
    bytes.withRange((array, offset, size) =>
      MemorySegment.copy(array, offset, segment, ValueLayout.JAVA_BYTE, 0L, size)
    )
    segment

  private def read(segment: MemorySegment, size: Int): Bytes =
    Bytes.wrap(segment.asSlice(0L, size.toLong).toArray(ValueLayout.JAVA_BYTE))

  private def size(bytes: Bytes): java.lang.Long = java.lang.Long.valueOf(bytes.size.toLong)

  /** What the library returned; an exception of the call is the [[Failure.Defect]]. */
  private def confined[A](body: Arena => Either[Failure, A]): Either[Failure, A] =
    Either
      .catchNonFatal(Using.resource(Arena.ofConfined())(body))
      .fold(e => Left(Failure.Defect(e)), identity)

  /** The `length` bytes the library wrote to `out`, a buffer of `capacity`. */
  private def written(out: MemorySegment, capacity: Int, length: Long): Either[Failure, Bytes] =
    if length < 0L || length > capacity.toLong then Left(PqShim.refusal(length))
    else Right(read(out, length.toInt))

  def abiVersion: Either[Failure, Long] = confined(_ => PqShim.call(handles.abiVersion))

  def verifyObject(key: Bytes, message: Bytes, signature: Bytes): Either[Failure, Boolean] =
    confined { arena =>
      PqShim
        .call(
          handles.verifyObject,
          in(arena, key),
          size(key),
          in(arena, message),
          size(message),
          in(arena, signature),
          size(signature)
        )
        .flatMap(PqShim.verdict)
    }

  def kesVerifyObject(
      root: Bytes,
      period: Long,
      message: Bytes,
      signature: Bytes
  ): Either[Failure, Boolean] =
    confined { arena =>
      PqShim
        .call(
          handles.kesVerifyObject,
          in(arena, root),
          size(root),
          java.lang.Long.valueOf(period),
          in(arena, message),
          size(message),
          in(arena, signature),
          size(signature)
        )
        .flatMap(PqShim.verdict)
    }

  def vrfVerify(
      setup: VrfParamsSeed,
      key: Bytes,
      message: Bytes,
      output: Bytes,
      proof: Bytes
  ): Either[Failure, Boolean] =
    confined { arena =>
      PqShim
        .call(
          handles.vrfVerify,
          in(arena, setup.bytes),
          in(arena, key),
          size(key),
          in(arena, message),
          size(message),
          in(arena, output),
          size(output),
          in(arena, proof),
          size(proof)
        )
        .flatMap(PqShim.verdict)
    }

  /** `pqcrypto.PublicKeyObject` (`pqcrypto/sign.go:64-74`): the key object of a signature scheme's
    * seed. A seed of another size than the scheme's is [[Failure.Malformed]].
    */
  def publicKeyObject(algorithm: PqAlgorithm, seed: Bytes): Either[Failure, Bytes] =
    confined { arena =>
      val out = arena.allocate(Sizes.Object.toLong)
      PqShim
        .call(
          handles.publicKeyObject,
          java.lang.Short.valueOf(algorithm.id.toShort),
          in(arena, seed),
          size(seed),
          out,
          java.lang.Long.valueOf(Sizes.Object.toLong)
        )
        .flatMap(written(out, Sizes.Object, _))
    }

  /** `pqcrypto.SignObject` (`pqcrypto/sign.go:78-88`). */
  def signObject(algorithm: PqAlgorithm, seed: Bytes, message: Bytes): Either[Failure, Bytes] =
    confined { arena =>
      val out = arena.allocate(Sizes.Object.toLong)
      PqShim
        .call(
          handles.signObject,
          java.lang.Short.valueOf(algorithm.id.toShort),
          in(arena, seed),
          size(seed),
          in(arena, message),
          size(message),
          out,
          java.lang.Long.valueOf(Sizes.Object.toLong)
        )
        .flatMap(written(out, Sizes.Object, _))
    }

  /** The raw root key and the signature object of `message` at `period`, of the Sum6KES-FN-DSA-512
    * key of a 32-byte `seed` (`kes.Sum6FNDSA512.KeyGen`, gouroboros ab1345fcdf
    * `kes/sum_leaf.go:222-248`, evolved by `Update`; `pqcrypto.KESSignObject`,
    * `pqcrypto/kes.go:66-77`). The key is derived anew on each call: for checks and tests.
    */
  def kesSignAt(
      scheme: PqKesScheme,
      seed: Bytes,
      period: Long,
      message: Bytes
  ): Either[Failure, (Bytes, Bytes)] =
    confined { arena =>
      val root = arena.allocate(Sizes.KesRoot.toLong)
      val out = arena.allocate(Sizes.Object.toLong)
      PqShim
        .call(
          handles.kesSignAt,
          java.lang.Short.valueOf(scheme.algorithm.id.toShort),
          in(arena, seed),
          size(seed),
          java.lang.Long.valueOf(period),
          in(arena, message),
          size(message),
          root,
          out,
          java.lang.Long.valueOf(Sizes.Object.toLong)
        )
        .flatMap(written(out, Sizes.Object, _))
        .map(signature => (read(root, Sizes.KesRoot), signature))
    }

  /** `VRFParams.PublicKeyObject` (`pqcrypto/vrf.go:42-45`): the LaV key object of a 32-byte seed.
    */
  def vrfPublicKeyObject(setup: VrfParamsSeed, seed: VrfParamsSeed): Either[Failure, Bytes] =
    confined { arena =>
      val out = arena.allocate(Sizes.Object.toLong)
      PqShim
        .call(
          handles.vrfPublicKeyObject,
          in(arena, setup.bytes),
          in(arena, seed.bytes),
          out,
          java.lang.Long.valueOf(Sizes.Object.toLong)
        )
        .flatMap(written(out, Sizes.Object, _))
    }

  /** `VRFParams.Prove` (`pqcrypto/vrf.go:49-60`): the 128-byte output and the proof object. */
  def vrfProve(
      setup: VrfParamsSeed,
      seed: VrfParamsSeed,
      message: Bytes
  ): Either[Failure, (Bytes, Bytes)] =
    confined { arena =>
      val value = arena.allocate(Sizes.VrfOutput.toLong)
      val out = arena.allocate(Sizes.VrfProof.toLong)
      PqShim
        .call(
          handles.vrfProve,
          in(arena, setup.bytes),
          in(arena, seed.bytes),
          in(arena, message),
          size(message),
          value,
          out,
          java.lang.Long.valueOf(Sizes.VrfProof.toLong)
        )
        .flatMap(written(out, Sizes.VrfProof, _))
        .map(proof => (read(value, Sizes.VrfOutput), proof))
    }

object PqShim:
  /** The version `scarab_pq_abi_version` must return (`AbiVersion`, `native/pqshim/shim.go`). */
  val AbiVersion: Long = 3L

  /** Why a call gave no verdict or no bytes. */
  enum Failure:
    /** `pqcrypto` returned an error: for a verifier a malformed object, or a key and a signature or
      * proof of different schemes (`ErrMalformed`); for the others a seed of the wrong size.
      */
    case Malformed

    /** A result outside the function's contract. */
    case UnexpectedResult(code: Long)

    /** The Go code under the function panicked and the library recovered it (`codePanicked`,
      * `native/pqshim/shim.go`): the provider's defect, with no verdict on the input.
      */
    case Panicked

    /** The call threw. */
    case Defect(cause: Throwable)

  /** A verifier's result code (`native/pqshim/shim.go`): 1 and 0 are the verdict. */
  private[pq] def verdict(code: Long): Either[Failure, Boolean] = code match
    case 1L => Right(true)
    case 0L => Right(false)
    case _  => Left(refusal(code))

  /** A result code that is neither a verdict nor a length: -1 is the library's `codeMalformed`, -3
    * its `codePanicked`; any other, with -2 (a buffer of this binding was too small), is outside
    * the contract.
    */
  private[pq] def refusal(code: Long): Failure = code match
    case -1L => Failure.Malformed
    case -3L => Failure.Panicked
    case _   => Failure.UnexpectedResult(code)

  /** What the library must compute right when it is loaded. */
  enum KnownAnswer:
    case FnDsaPublicKey, FnDsaSignature, FnDsaTampered, FnDsaMalformed
    case KesSignature, KesOtherPeriod
    case VrfPublicKey, VrfProof, VrfOtherMessage

  /** Why there is no library to verify with. */
  enum Unavailable:
    case Missing(path: String)
    case Unloadable(path: String, cause: Throwable)
    case MissingFunction(name: String)
    case WrongAbiVersion(actual: Either[Failure, Long])
    case WrongAnswer(answer: KnownAnswer, actual: Either[Failure, Boolean])

    def message: String = this match
      case Missing(path)           => s"the post-quantum library $path is not a file"
      case Unloadable(path, cause) => s"the post-quantum library $path does not load: $cause"
      case MissingFunction(name)   => s"the post-quantum library has no function $name"
      case WrongAbiVersion(actual) =>
        s"the post-quantum library's ABI version is $actual, not $AbiVersion"
      case WrongAnswer(answer, actual) =>
        s"the post-quantum library fails its known answer $answer: $actual"

  private[pq] object Sizes:
    /** Room for any key or signature object but a vote list: the largest is SLH-DSA's signature,
      * 7,860 bytes.
      */
    val Object: Int = 16384

    /** The largest proof object (`algSpecs`, `pqcrypto/object.go:137-141`). */
    val VrfProof: Int = PqObject.HeaderSize + 24 * 1024
    val VrfOutput: Int = 128
    val KesRoot: Int = 32

  final private[pq] case class Handles(
      abiVersion: MethodHandle,
      verifyObject: MethodHandle,
      publicKeyObject: MethodHandle,
      signObject: MethodHandle,
      kesVerifyObject: MethodHandle,
      kesSignAt: MethodHandle,
      vrfPublicKeyObject: MethodHandle,
      vrfProve: MethodHandle,
      vrfVerify: MethodHandle
  )

  private val A = ValueLayout.ADDRESS
  private val I = ValueLayout.JAVA_INT
  private val S = ValueLayout.JAVA_SHORT
  // `size_t`, `uint64_t` and `long`, all 64 bits in the x86-64 and AArch64 Linux ABIs
  private val J = ValueLayout.JAVA_LONG

  private def call(handle: MethodHandle, arguments: AnyRef*): Either[Failure, Long] =
    Either
      .catchNonFatal(handle.invokeWithArguments(arguments*))
      .leftMap(Failure.Defect(_))
      .flatMap {
        case i: java.lang.Integer => Right(i.longValue)
        case l: java.lang.Long    => Right(l.longValue)
        case _                    => Left(Failure.UnexpectedResult(Long.MinValue))
      }

  private def handles(lookup: SymbolLookup): Either[Unavailable, Handles] =
    def function(name: String, descriptor: FunctionDescriptor): Either[Unavailable, MethodHandle] =
      lookup
        .find(name)
        .toScala
        .map(Linker.nativeLinker().downcallHandle(_, descriptor))
        .toRight(Unavailable.MissingFunction(name))
    (
      function("scarab_pq_abi_version", FunctionDescriptor.of(I)),
      function("scarab_pq_verify_object", FunctionDescriptor.of(I, A, J, A, J, A, J)),
      function("scarab_pq_public_key_object", FunctionDescriptor.of(J, S, A, J, A, J)),
      function("scarab_pq_sign_object", FunctionDescriptor.of(J, S, A, J, A, J, A, J)),
      function("scarab_pq_kes_verify_object", FunctionDescriptor.of(I, A, J, J, A, J, A, J)),
      function("scarab_pq_kes_sign_at", FunctionDescriptor.of(J, S, A, J, J, A, J, A, A, J)),
      function("scarab_pq_vrf_public_key_object", FunctionDescriptor.of(J, A, A, A, J)),
      function("scarab_pq_vrf_prove", FunctionDescriptor.of(J, A, A, A, J, A, A, J)),
      function("scarab_pq_vrf_verify", FunctionDescriptor.of(I, A, A, J, A, J, A, J, A, J))
    ).mapN(Handles.apply)

  /** The known answers. The keys of fixed seeds are deterministic, and their Blake2b-256 hashes are
    * pinned here, measured from the library built from `native/pqshim` at gouroboros ab1345fcdf;
    * signatures and proofs are checked by verifying them, and a changed message, another period and
    * an object of the wrong kind must be refused.
    */
  private[pq] def knownAnswers(shim: PqShim): Either[Unavailable, Unit] =
    val message = Bytes(Vector.fill(32)(0x5a.toByte))
    val other = Bytes(Vector.fill(32)(0x5b.toByte))
    val seed = Bytes(Vector.fill(32)(0x07.toByte))
    def answer(which: KnownAnswer)(actual: Either[Failure, Boolean]): Either[Unavailable, Unit] =
      Either.cond(actual == Right(true), (), Unavailable.WrongAnswer(which, actual))
    def refused(which: KnownAnswer)(actual: Either[Failure, Boolean]): Either[Unavailable, Unit] =
      Either.cond(actual == Right(false), (), Unavailable.WrongAnswer(which, actual))
    def hashIs(pinned: Either[Bytes.HexError, Bytes])(bytes: Bytes): Boolean =
      pinned.contains(Blake2b.hash256.hash(bytes))
    val setups =
      (
        VrfParamsSeed.fromBytes(Bytes(Vector.fill(32)(0x42.toByte))),
        VrfParamsSeed.fromBytes(seed)
      ).tupled
    val key = shim.publicKeyObject(PqAlgorithm.FnDsa512, seed)
    val signature = shim.signObject(PqAlgorithm.FnDsa512, seed, message)
    def verify(m: Bytes): Either[Failure, Boolean] =
      (key, signature).tupled.flatMap((k, s) => shim.verifyObject(k, m, s))
    val malformed = key.flatMap(k => shim.verifyObject(k, message, k))
    val kes = shim.kesSignAt(PqKesScheme.Sum6FnDsa512, seed, 1L, message)
    def kesVerify(period: Long): Either[Failure, Boolean] =
      kes.flatMap((root, s) => shim.kesVerifyObject(root, period, message, s))
    val vrf = setups.toRight(Failure.Malformed)
    val vrfKey = vrf.flatMap((setup, vrfSeed) => shim.vrfPublicKeyObject(setup, vrfSeed))
    val proved = vrf.flatMap((setup, vrfSeed) => shim.vrfProve(setup, vrfSeed, message))
    def vrfVerify(m: Bytes): Either[Failure, Boolean] =
      (vrf, vrfKey, proved).tupled.flatMap { case ((setup, _), k, (output, proof)) =>
        shim.vrfVerify(setup, k, m, output, proof)
      }
    for
      _ <- answer(KnownAnswer.FnDsaPublicKey)(key.map(hashIs(KnownAnswers.fnDsaPublicKey)))
      _ <- answer(KnownAnswer.FnDsaSignature)(verify(message))
      _ <- refused(KnownAnswer.FnDsaTampered)(verify(other))
      _ <- Either.cond(
        malformed == Left(Failure.Malformed),
        (),
        Unavailable.WrongAnswer(KnownAnswer.FnDsaMalformed, malformed)
      )
      _ <- answer(KnownAnswer.KesSignature)(kesVerify(1L))
      _ <- refused(KnownAnswer.KesOtherPeriod)(kesVerify(2L))
      _ <- answer(KnownAnswer.VrfPublicKey)(vrfKey.map(hashIs(KnownAnswers.vrfPublicKey)))
      _ <- answer(KnownAnswer.VrfProof)(vrfVerify(message))
      _ <- refused(KnownAnswer.VrfOtherMessage)(vrfVerify(other))
    yield ()

  private[pq] object KnownAnswers:
    /** Blake2b-256 of the FN-DSA-512 key object of the seed of 32 bytes 0x07. */
    val fnDsaPublicKey =
      Bytes.fromHex("704deb4bd5543d6661a46bc3e73ee8a31a9a837878d277278edde49081189091")

    /** Blake2b-256 of the LaV key object of the seed of 32 bytes 0x07 under the setup of 32 bytes
      * 0x42.
      */
    val vrfPublicKey =
      Bytes.fromHex("1fccace96ce3f13ef66834b2693fbf52c50609320a9d354f342ab8cca9f6ef0e")

  private def loadFrom(path: Path): Either[Unavailable, PqShim] =
    for
      _ <- Either.cond(Files.isRegularFile(path), (), Unavailable.Missing(path.toString))
      // an UnsatisfiedLinkError is not thrown here: `libraryLookup` reports a library that does
      // not load with an IllegalArgumentException
      lookup <- Either
        .catchNonFatal(SymbolLookup.libraryLookup(path, Arena.global()))
        .leftMap(Unavailable.Unloadable(path.toString, _))
      found <- handles(lookup)
      shim = new PqShim(found)
      version = shim.abiVersion
      _ <- Either.cond(version == Right(AbiVersion), (), Unavailable.WrongAbiVersion(version))
      _ <- knownAnswers(shim)
    yield shim

  /** The library at `path`, loaded for the life of the process and checked: every function is
    * there, the ABI version is [[AbiVersion]] and the known answers hold. Otherwise the reason is
    * raised.
    */
  def load[F[_]: Sync](path: Path)(using raise: Raise[F, Unavailable]): F[PqShim] =
    Sync[F].blocking(loadFrom(path)).flatMap(_.fold(raise.raise, _.pure[F]))

  /** [[load]] with the reason as a value, for callers without the capability. */
  def loadEither[F[_]: Sync](path: Path): F[Either[Unavailable, PqShim]] =
    Sync[F].blocking(loadFrom(path))
