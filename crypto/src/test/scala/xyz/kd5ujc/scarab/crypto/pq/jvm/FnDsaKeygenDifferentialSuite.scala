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
import scala.util.Using
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import munit.{CatsEffectSuite, ScalaCheckSuite}
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqShim, PqShimLibrary}

/** [[FnDsaKeygen]] against the library of `native/pqshim` (gouroboros 21e6ecb575 with go-fn-dsa
  * v0.3.0): for random 32-byte seeds, the signing and verifying keys are the bytes the library's
  * FN-DSA-512 KES leaf derives (`ExpandKey`, `kes/leaf.go:118-121`, by `scarab_pq_fndsa_keygen`),
  * the verifying key is the body of the library's key object of the seed, and it verifies, by
  * [[FnDsa512]], what the library signs with the seed. Skipped where the library is not built.
  */
class FnDsaKeygenDifferentialSuite extends CatsEffectSuite with ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(256)

  /** The library, and its key generation for the tests, which [[PqShim]] does not bind. */
  final private case class Oracle(shim: PqShim, keygen: MethodHandle)

  private val oracle = ResourceSuiteLocalFixture(
    "pq-library",
    Resource.eval(
      PqShimLibrary.loaded.flatMap(
        _.traverse(shim =>
          IO.blocking(
            Oracle(
              shim,
              Linker
                .nativeLinker()
                .downcallHandle(
                  SymbolLookup
                    .libraryLookup(PqShimLibrary.path, Arena.global())
                    .find("scarab_pq_fndsa_keygen")
                    .orElseThrow(),
                  FunctionDescriptor.of(J, A, J, A, J, A, J)
                )
            )
          )
        )
      )
    )
  )
  override def munitFixtures = List(oracle)

  private val A = ValueLayout.ADDRESS
  private val J = ValueLayout.JAVA_LONG

  private def library: Oracle =
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    oracle().fold(why => fail(why.toString), identity)

  /** What `scarab_pq_fndsa_keygen` returns for `seed`: its code, and the keys where it made them.
    */
  private def libraryKeys(o: Oracle, seed: Bytes): (Long, Bytes, Bytes) =
    Using.resource(Arena.ofConfined()) { arena =>
      val in = arena.allocate(math.max(1, seed.size).toLong)
      MemorySegment.copy(seed.toArray, 0, in, ValueLayout.JAVA_BYTE, 0L, seed.size)
      val sk = arena.allocate(4096L)
      val vk = arena.allocate(4096L)
      val code = o.keygen.invokeWithArguments(
        in,
        java.lang.Long.valueOf(seed.size.toLong),
        sk,
        java.lang.Long.valueOf(4096L),
        vk,
        java.lang.Long.valueOf(4096L)
      ) match
        case l: java.lang.Long => l.longValue
        case other             => fail(s"scarab_pq_fndsa_keygen returned $other")
      def read(segment: MemorySegment, size: Int): Bytes =
        Bytes.wrap(segment.asSlice(0L, size.toLong).toArray(ValueLayout.JAVA_BYTE))
      if code > 0 then (code, read(sk, code.toInt), read(vk, FnDsaKeygen.VerifyingKeySize))
      else (code, Bytes.empty, Bytes.empty)
    }

  private def bytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(l => Bytes.wrap(l.toArray))
  private val seeds: Gen[Bytes] = bytes(FnDsaKeygen.SeedSize)
  private val messages: Gen[Bytes] = Gen.choose(0, 300).flatMap(bytes)

  /** The body of a post-quantum object, after its four header bytes (`pqcrypto/object.go`). */
  private def body(e: Either[PqShim.Failure, Bytes]): Bytes =
    e.fold(why => fail(why.toString), _.drop(4))

  property("for 256 random seeds the keys are the library's, byte for byte") {
    val o = library
    Prop.forAll(seeds, messages) { (seed, message) =>
      val (code, signing, verifying) = libraryKeys(o, seed)
      assertEquals(code, FnDsaKeygen.SigningKeySize.toLong, "the library's signing key size")
      FnDsaKeygen.fromSeed(seed) match
        case Left(why) => fail(s"refused: $why")
        case Right(pair) =>
          val (jvmSigning, jvmVerifying) = (pair.signingKey, pair.verifyingKey)
          assertEquals(jvmSigning.hex, signing.hex, s"signing key of ${seed.hex}")
          assertEquals(jvmVerifying.hex, verifying.hex, s"verifying key of ${seed.hex}")
          assertEquals(
            jvmVerifying.hex,
            body(o.shim.publicKeyObject(PqAlgorithm.FnDsa512, seed)).hex,
            "the library's key object"
          )
          val signature = body(o.shim.signObject(PqAlgorithm.FnDsa512, seed, message))
          assert(FnDsa512.verify(jvmVerifying, message, signature), "the library's signature")
    }
  }

  test("a seed the library's leaf refuses, the JVM refuses: 0, 31 and 33 bytes") {
    val o = library
    List(0, 31, 33).foreach { size =>
      val seed = Bytes.wrap(new Array[Byte](size))
      assertEquals(libraryKeys(o, seed)._1, -1L, s"the library on $size bytes")
      assertEquals(FnDsaKeygen.fromSeed(seed), Left(FnDsaKeygen.Refusal.SeedSize(size)))
    }
  }
