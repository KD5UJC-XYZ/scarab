// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.lang.foreign.{
  Arena,
  FunctionDescriptor,
  Linker,
  MemorySegment,
  SymbolLookup,
  ValueLayout
}
import java.lang.invoke.MethodHandle
import scala.jdk.OptionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqShimLibrary

/** go-fn-dsa v0.3.0 itself, raw, through the library of `native/pqshim` (`native/pqshim/fndsa.go`):
  * KeyGen of a 32-byte seed as the KES leaf derives its key, and Sign and Verify with no pre-hash,
  * a context and, for Sign, the 40 bytes of its random input given. The oracle the JVM signer is
  * compared with; [[FnDsaLibrary.load]] is `None` where the library is not built.
  */
final class FnDsaLibrary private (
    expand: MethodHandle,
    signWith: MethodHandle,
    check: MethodHandle
):
  import FnDsaLibrary.Result

  private def in(arena: Arena, bytes: Bytes): MemorySegment =
    val segment = arena.allocate(math.max(1, bytes.size).toLong)
    MemorySegment.copy(bytes.toArray, 0, segment, ValueLayout.JAVA_BYTE, 0L, bytes.size)
    segment

  private def size(bytes: Bytes): java.lang.Long = java.lang.Long.valueOf(bytes.size.toLong)

  private def read(segment: MemorySegment, size: Long): Bytes =
    Bytes.wrap(segment.asSlice(0L, size).toArray(ValueLayout.JAVA_BYTE))

  private def code(result: AnyRef): Long = result match
    case i: java.lang.Integer => i.longValue
    case l: java.lang.Long    => l.longValue
    case _                    => Long.MinValue

  /** The signing and verifying keys of `seed` (`fndsa.KeyGen(9, bytes.NewReader(seed))`). */
  def expandKey(seed: Bytes): Result[(Bytes, Bytes)] =
    Using.resource(Arena.ofConfined()) { arena =>
      val sk = arena.allocate(4096L)
      val vk = arena.allocate(4096L)
      val n = code(
        expand.invokeWithArguments(in(arena, seed), size(seed), sk, long(4096), vk, long(4096))
      )
      Either.cond(n > 0, (read(sk, n), read(vk, FnDsa512.KeySize.toLong)), n)
    }

  /** `fndsa.Sign(bytes.NewReader(entropy), key, context, 0, message)`. */
  def sign(key: Bytes, context: Bytes, message: Bytes, entropy: Bytes): Result[Bytes] =
    Using.resource(Arena.ofConfined()) { arena =>
      val out = arena.allocate(4096L)
      val n = code(
        signWith.invokeWithArguments(
          in(arena, key),
          size(key),
          in(arena, context),
          size(context),
          in(arena, message),
          size(message),
          in(arena, entropy),
          size(entropy),
          out,
          long(4096)
        )
      )
      Either.cond(n > 0, read(out, n), n)
    }

  /** `fndsa.Verify(key, context, 0, message, signature)`. */
  def verify(key: Bytes, context: Bytes, message: Bytes, signature: Bytes): Result[Boolean] =
    Using.resource(Arena.ofConfined()) { arena =>
      code(
        check.invokeWithArguments(
          in(arena, key),
          size(key),
          in(arena, context),
          size(context),
          in(arena, message),
          size(message),
          in(arena, signature),
          size(signature)
        )
      ) match
        case 1L => Right(true)
        case 0L => Right(false)
        case n  => Left(n)
    }

  private def long(n: Int): java.lang.Long = java.lang.Long.valueOf(n.toLong)

object FnDsaLibrary:
  /** A result, or the library's code: -1 refused, -2 too small a buffer, -3 a recovered panic. */
  type Result[A] = Either[Long, A]

  val Refused: Long = -1L
  val Recovered: Long = -3L

  private val A = ValueLayout.ADDRESS
  private val I = ValueLayout.JAVA_INT
  private val J = ValueLayout.JAVA_LONG

  /** The library at [[PqShimLibrary.path]], where it is built and has the three functions. */
  def load: Option[FnDsaLibrary] =
    Option.when(PqShimLibrary.present)(()).flatMap { _ =>
      val lookup = SymbolLookup.libraryLookup(PqShimLibrary.path, Arena.global())
      def function(name: String, descriptor: FunctionDescriptor): Option[MethodHandle] =
        lookup.find(name).toScala.map(Linker.nativeLinker().downcallHandle(_, descriptor))
      for
        expand <- function("scarab_pq_fndsa_expand_key", FunctionDescriptor.of(J, A, J, A, J, A, J))
        sign <- function(
          "scarab_pq_fndsa_sign_with",
          FunctionDescriptor.of(J, A, J, A, J, A, J, A, J, A, J)
        )
        verify <- function(
          "scarab_pq_fndsa_verify",
          FunctionDescriptor.of(I, A, J, A, J, A, J, A, J)
        )
      yield new FnDsaLibrary(expand, sign, verify)
    }
