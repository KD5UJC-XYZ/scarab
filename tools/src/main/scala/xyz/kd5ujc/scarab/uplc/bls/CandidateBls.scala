// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import java.lang.foreign.{
  Arena,
  FunctionDescriptor,
  Linker,
  MemoryLayout,
  MemorySegment,
  SymbolLookup
}
import java.lang.foreign.ValueLayout.{ADDRESS, JAVA_BYTE, JAVA_INT, JAVA_LONG}
import java.lang.invoke.MethodHandle
import java.nio.file.Path
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes

/** A BLS12-381 library behind the C interface of `scripts/bench/bls/scarab_bls.h` (#2056, stage 2),
  * called through Java's foreign-function interface. What the interface leaves to its caller is
  * done here, as [[Bls12_381]] does it: an encoding's length, a tag's length, a scalar's bound and
  * its reduction.
  *
  * A value is an array of the library's bytes on the Java heap, copied into memory of the call's
  * own. So the library never has a value itself and cannot change one; with `guarded`, a call that
  * changes its copy of an operand is a fault all the same.
  */
final class CandidateBls(library: Path, guarded: Boolean) extends BlsBackend:
  import CandidateBls.*

  type P1 = Value
  type P2 = Value
  type Ml = Value

  private val linker = Linker.nativeLinker()
  private val symbols = SymbolLookup.libraryLookup(library, Arena.global())

  private def handle(name: String, result: Option[MemoryLayout], arguments: MemoryLayout*) =
    val descriptor = result.fold(FunctionDescriptor.ofVoid(arguments*))(
      FunctionDescriptor.of(_, arguments*)
    )
    linker.downcallHandle(symbols.findOrThrow(s"sb_$name"), descriptor)
  private def status(name: String, arguments: MemoryLayout*): MethodHandle =
    handle(name, Some(JAVA_INT), arguments*)

  locally {
    val code = (status("init").invokeExact(): Int)
    if code != 0 then throw new IllegalStateException(s"$library: sb_init gives $code")
  }

  val name: String =
    val text = (handle("name", Some(ADDRESS)).invokeExact(): MemorySegment)
    text.reinterpret(Long.MaxValue).getString(0)

  private val (size1, size2, sizeMl) = Using.resource(Arena.ofConfined()) { arena =>
    val out = arena.allocate(JAVA_LONG, 3)
    val _: Unit = handle("sizes", None, ADDRESS).invokeExact(out)
    def size(i: Long): Int = out.getAtIndex(JAVA_LONG, i).toInt
    (size(0), size(1), size(2))
  }

  /** What `call` gives for the memory of its result and of its operands, copies of `operands`. A
    * library that changes one is at fault, though the values themselves are out of its reach.
    */
  private def calling[A](size: Int, operands: Value*)(
      call: (MemorySegment, IndexedSeq[MemorySegment]) => Int
  )(result: (Int, MemorySegment) => Either[BlsRefusal | BlsFault, A]) =
    Using.resource(Arena.ofConfined()) { arena =>
      def room(size: Int): MemorySegment = arena.allocate(size.max(1).toLong, Alignment)
      val out = room(size)
      val in = operands.toVector.map { operand =>
        val segment = room(operand.length)
        MemorySegment.copy(operand, 0, segment, JAVA_BYTE, 0L, operand.length)
        segment
      }
      val code = call(out, in)
      val changed = guarded && operands
        .zip(in)
        .exists((operand, segment) =>
          !segment.asSlice(0L, operand.length.toLong).toArray(JAVA_BYTE).sameElements(operand)
        )
      if changed then Left(BlsFault(s"$name changed an operand")) else result(code, out)
    }

  private def value(code: Int, out: MemorySegment): Either[BlsRefusal | BlsFault, Value] =
    code match
      case 0     => Right(out.toArray(JAVA_BYTE))
      case 1     => Left(BlsRefusal.BadEncoding)
      case 2     => Left(BlsRefusal.PointNotOnCurve)
      case 3     => Left(BlsRefusal.PointNotInGroup)
      case other => Left(BlsFault(s"$name gives $other"))
  private def verdict(code: Int): Either[BlsRefusal | BlsFault, Boolean] =
    code match
      case 0     => Right(false)
      case 1     => Right(true)
      case other => Left(BlsFault(s"$name gives $other"))

  private final class NativeGroup(group: Int, size: Int, compressed: Int) extends BlsGroup[Value]:
    private val uncompressing = status(s"g${group}_uncompress", ADDRESS, ADDRESS)
    private val compressing = status(s"g${group}_compress", ADDRESS, ADDRESS)
    private val adding = status(s"g${group}_add", ADDRESS, ADDRESS, ADDRESS)
    private val negating = status(s"g${group}_neg", ADDRESS, ADDRESS)
    private val comparing = status(s"g${group}_equal", ADDRESS, ADDRESS)
    private val multiplying = status(s"g${group}_mul", ADDRESS, ADDRESS, ADDRESS)
    private val summing = status(s"g${group}_msm", ADDRESS, ADDRESS, ADDRESS, JAVA_LONG)
    private val hashing =
      status(s"g${group}_hash", ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG)

    def uncompress(bytes: Bytes): Result[Value] =
      if bytes.size != compressed then Left(BlsRefusal.BadEncoding)
      else
        calling(size, bytes.toArray)((out, in) => (uncompressing.invokeExact(out, in(0)): Int))(
          value
        )
    def compress(p: Value): Result[Bytes] =
      calling(compressed, p)((out, in) => (compressing.invokeExact(out, in(0)): Int))(value)
        .map(Bytes.wrap(_))
    def add(a: Value, b: Value): Result[Value] =
      calling(size, a, b)((out, in) => (adding.invokeExact(out, in(0), in(1)): Int))(value)
    def neg(a: Value): Result[Value] =
      calling(size, a)((out, in) => (negating.invokeExact(out, in(0)): Int))(value)
    def equal(a: Value, b: Value): Result[Boolean] =
      calling(0, a, b)((_, in) => (comparing.invokeExact(in(0), in(1)): Int))((code, _) =>
        verdict(code)
      )
    def scalarMul(k: BigInt, a: Value, bounded: Boolean): Result[Value] =
      if bounded && Bls12_381.scalarOutOfBounds(k) then Left(BlsRefusal.ScalarOutOfBounds)
      else
        calling(size, a, encoded(k))((out, in) =>
          (multiplying.invokeExact(out, in(0), in(1)): Int)
        )(value)
    def multiScalarMul(ks: Vector[BigInt], ps: Vector[Value]): Result[Value] =
      if ks.exists(Bls12_381.scalarOutOfBounds) then Left(BlsRefusal.ScalarOutOfBounds)
      else
        val terms = ks.zip(ps)
        val points = Array.concat(terms.map(_._2)*)
        val scalars = Array.concat(terms.map((k, _) => encoded(k))*)
        calling(size, points, scalars)((out, in) =>
          (summing.invokeExact(out, in(0), in(1), terms.size.toLong): Int)
        )(value)
    def hashToGroup(message: Bytes, dst: Bytes): Result[Value] =
      if dst.size > Bls12_381.MaxDstLength then Left(BlsRefusal.DstTooBig)
      else
        calling(size, message.toArray, dst.toArray)((out, in) =>
          (hashing.invokeExact(
            out,
            in(0),
            message.size.toLong,
            in(1),
            dst.size.toLong
          ): Int)
        )(value)

  val g1: BlsGroup[Value] = NativeGroup(1, size1, 48)
  val g2: BlsGroup[Value] = NativeGroup(2, size2, 96)

  private val looping = status("miller", ADDRESS, ADDRESS, ADDRESS)
  private val combining = status("ml_mul", ADDRESS, ADDRESS, ADDRESS)
  private val verifying = status("final_verify", ADDRESS, ADDRESS)

  def millerLoop(a: Value, b: Value): Result[Value] =
    calling(sizeMl, a, b)((out, in) => (looping.invokeExact(out, in(0), in(1)): Int))(value)
  def mulMlResult(a: Value, b: Value): Result[Value] =
    calling(sizeMl, a, b)((out, in) => (combining.invokeExact(out, in(0), in(1)): Int))(value)
  def finalVerify(a: Value, b: Value): Result[Boolean] =
    calling(0, a, b)((_, in) => (verifying.invokeExact(in(0), in(1)): Int))((code, _) =>
      verdict(code)
    )

object CandidateBls:
  type Value = Array[Byte]

  private val Alignment = 16L

  /** A scalar modulo the group's order, in 32 bytes. */
  private def encoded(k: BigInt): Array[Byte] =
    val bytes = k.mod(BlsCurve.R).toByteArray.dropWhile(_ == 0)
    Array.fill[Byte](32 - bytes.length)(0) ++ bytes
