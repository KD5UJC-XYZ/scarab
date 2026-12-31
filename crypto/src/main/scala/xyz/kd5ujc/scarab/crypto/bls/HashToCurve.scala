// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import java.lang.foreign.{
  AddressLayout,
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
import supranational.blst.{P1, P2}
import xyz.kd5ujc.scarab.codec.Bytes

/** The libblst in use exports no function of this name. */
final case class MissingBlstFunction(name: String)

/** A function of the libblst in use: where it lies in this process, and the handle that calls it.
  */
final private[bls] case class BlstFunction(name: String, address: Long, call: MethodHandle)

/** blst's `blst_hash_to_g1` and `blst_hash_to_g2` (RFC 9380, the suites
  * `BLS12381G1_XMD:SHA-256_SSWU_RO_` and `BLS12381G2_XMD:SHA-256_SSWU_RO_`), with the domain
  * separation tag as bytes and a length, as the reference calls them (`blsHash`,
  * cardano-crypto-class `BLS12_381/Internal.hs:1004-1017` at cardano-base `12168e4b`).
  *
  * jblst's own `hash_to` takes the tag as a Java string, which cannot carry every byte string, so
  * these calls go to the same functions of the same library through Java's foreign-function
  * interface: the library `blstJNI` has loaded, which [[Blst.verify]] checks at start-up, with a
  * known answer for each of the two (ADR 0025, amendment of 2026-12-30).
  */
object HashToCurve:
  /** The two functions called for a group: the hash, whose result is blst's point in Jacobian
    * coordinates (`blst_p1`, `blst_p2`: three coordinates in limbs of 64 bits), and the point's
    * serialization, uncompressed, which jblst's constructors read.
    */
  private final class Calls(group: String, pointLimbs: Long, serializedSize: Int):
    private val hashName = s"blst_hash_to_g$group"
    private val serializeName = s"blst_p${group}_serialize"

    // void blst_hash_to_g1(blst_p1 *out, const byte *msg, size_t msg_len,
    //                      const byte *DST, size_t DST_len, const byte *aug, size_t aug_len)
    private lazy val hash: Either[MissingBlstFunction, BlstFunction] =
      function(hashName)(Pointer, Pointer, Size, Pointer, Size, Pointer, Size)

    // void blst_p1_serialize(byte out[96], const blst_p1 *in)
    private lazy val serialize: Either[MissingBlstFunction, BlstFunction] =
      function(serializeName)(Pointer, Pointer)

    /** What [[apply]] calls. */
    def functions: Either[MissingBlstFunction, Vector[BlstFunction]] =
      for
        hashTo <- hash
        serializeTo <- serialize
      yield Vector(hashTo, serializeTo)

    def apply(message: Bytes, tag: Bytes): Either[MissingBlstFunction, Array[Byte]] =
      for
        hashTo <- hash
        serializeTo <- serialize
      yield Using.resource(Arena.ofConfined()) { arena =>
        val point = arena.allocate(ValueLayout.JAVA_LONG, pointLimbs)
        // signature-polymorphic: the ascribed Units are the handles' `void`
        val _: Unit = hashTo.call.invokeExact(
          point,
          native(arena, message),
          message.size.toLong,
          native(arena, tag),
          tag.size.toLong,
          MemorySegment.NULL,
          0L
        )
        val serialized = arena.allocate(serializedSize.toLong)
        val _: Unit = serializeTo.call.invokeExact(serialized, point)
        serialized.toArray(ValueLayout.JAVA_BYTE)
      }

  private val Pointer: AddressLayout = ValueLayout.ADDRESS

  /** `size_t` on every platform jblst has a library for: all are 64-bit. */
  private val Size: ValueLayout.OfLong = ValueLayout.JAVA_LONG

  private def native(arena: Arena, bytes: Bytes): MemorySegment =
    val segment = arena.allocate(bytes.size.toLong)
    bytes.withRange(MemorySegment.copy(_, _, segment, ValueLayout.JAVA_BYTE, 0L, _))
    segment

  /** The functions of the library `blstJNI` loads when it is initialised, which making a point
    * does. The lookup sees the libraries loaded by this class's own class loader, jblst's too, and
    * goes by name alone: that no other library there exports these names is a property of what
    * Scarab ships (ADR 0025, amendment of 2026-12-30).
    */
  private lazy val library: SymbolLookup =
    val _ = new P1()
    SymbolLookup.loaderLookup()

  private[bls] def function(name: String)(
      parameters: ValueLayout*
  ): Either[MissingBlstFunction, BlstFunction] =
    library
      .find(name)
      .toScala
      .toRight(MissingBlstFunction(name))
      .map { symbol =>
        val descriptor = FunctionDescriptor.ofVoid(parameters*)
        BlstFunction(
          name,
          symbol.address(),
          Linker.nativeLinker().downcallHandle(symbol, descriptor)
        )
      }

  private lazy val g1Calls = new Calls("1", 18, 96)
  private lazy val g2Calls = new Calls("2", 36, 192)

  /** The address in this process of each function the two hashes call, by name: what shows which
    * library they are from.
    */
  private[scarab] def addresses: Either[MissingBlstFunction, Vector[(String, Long)]] =
    for
      forG1 <- g1Calls.functions
      forG2 <- g2Calls.functions
    yield (forG1 ++ forG2).map(f => f.name -> f.address)

  /** The point of G1 that `message` hashes to under `tag`. An exception is the library's own. */
  def g1(message: Bytes, tag: Bytes): Either[MissingBlstFunction, P1] =
    g1Calls(message, tag).map(new P1(_))

  /** The point of G2 that `message` hashes to under `tag`, as [[g1]]. */
  def g2(message: Bytes, tag: Bytes): Either[MissingBlstFunction, P2] =
    g2Calls(message, tag).map(new P2(_))
