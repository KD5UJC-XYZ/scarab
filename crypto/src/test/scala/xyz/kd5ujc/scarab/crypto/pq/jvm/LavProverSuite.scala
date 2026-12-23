// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import munit.{CatsEffectSuite, ScalaCheckSuite}
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.{PqShim, PqShimLibrary, PqVrfKey, VrfParamsSeed}

/** [[LavProver]] against gouroboros 21e6ecb575: proofs it made under the public setup with given
  * coins, byte for byte, with their key objects and outputs; and the library of `native/pqshim`
  * (gouroboros's `VRFParams`, which draws the coins itself): on any seed and message its key object
  * and output are the JVM's, and the JVM's proof with any coins verifies in it and in [[Lav]]. A
  * case proves twice, once in each implementation, so the property runs 40 cases. The library parts
  * are skipped where it is not built.
  */
class LavProverSuite extends CatsEffectSuite with ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(40)

  private def get[E, A](e: Either[E, A]): A = e.fold(f => fail(f.toString), identity)
  private def hex(s: String): Bytes = get(Bytes.fromHex(s))

  /** The public devnet's setup (`PqPublicChainSuite`). */
  private val setup = VrfParamsSeed
    .fromBytes(hex("d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed"))
    .getOrElse(fail("not 32 bytes"))

  private val network = ResourceSuiteLocalFixture("pq-library", PqShimLibrary.network(setup))
  override def munitFixtures = List(network)

  private def library: PqShim.Network =
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    network().fold(why => fail(why.toString), identity)

  private lazy val jvm = JvmVerifier(setup)

  private lazy val params = Lav.Params.expand(setup)

  /** Proofs gouroboros made under the public setup with the coins given (a Go probe calling
    * `VRFParams.Prove` with `crypto/rand.Reader` yielding them): the seed, message and coins as
    * given, and the Blake2b-256 of the key object, the output and the proof object.
    */
  private val proofs = Vector(
    (
      "69ab1b455721486e6436d24c88a3c2f360243d9ca5be08d52930e21c4130b2b6",
      "0c0b3bc95f4b9deeedc9dd731b70bd4e05806c8ff0a3c305836c1f4ab4586095",
      "a19b35d3e28821620392fe5e27ba8adf4063b4faadf0063c0eefafa6bec79859",
      "1c4df349b4f0870af785590a02d07363ed8c72943645b99ada5a016f1e3ad174",
      "722bda6c3b4d46a606966c88ecfc9c4da741c5098cf887bac278420ed92dcc67",
      "e6e846b8268d57b44c8a131f2fed6a4a41cdf0fbd684801923613c63af6a4b81"
    ),
    (
      "c757a2d688c7a6654c7739a2b86774d189854c0b1b197ef353f4c567793f799e",
      "b26fe3ab3cd38d894dcffb8c49bbb77bfe4c49c7bbf633c2852da06a91f01cacb26fe3ab3c",
      "c6720ff4d5b18bc0684f0ac5a740852526fefc96194112ed871c60b7e7e7438b",
      "9a76a8fd20748c62d8cd36905a5535071947de5b5610b528bc79c37033e88610",
      "4fbf35104d651597b67dab89e14028a1748ee9cba0d3743a0b13c2a204435b1b",
      "229f436f21e29fd839de2787ec080cdb23edd1c0e7716b1b2983602cee8eeb6a"
    ),
    (
      "2831afba01971a17ac65bfc2e077ea853423ccb471a948b7ce1d89b16ee10aff",
      "c0a796b2e4d0de0e1084d96950b0aa559c47614b48643381488c3c94104c0270c0a796b2e4d0de0e1084" +
        "d96950b0aa559c47614b48643381488c3c94104c0270c0a796b2e4d0de0e1084",
      "946ca97794e97f84c20da1f8f002d7c6e135f35abf1c3ded1072b134bc64f69c",
      "89973fd88164208131f756e06f079b9a3a81e1074d5e6748f205dbcbf48993be",
      "11c6ac1af5897f113d1531bff481d004be4d2ba64f09cd6b9fab6fdf1bb9c50e",
      "9d9dc8f169c62188879962f84918a2efc844d62f83210281ddf44397f14976c7"
    )
  )

  test(
    "gouroboros's proofs, byte for byte: the key object, the output and the proof of the coins"
  ) {
    proofs.foreach { (seed, message, coins, keyDigest, outputDigest, proofDigest) =>
      def digest(b: Bytes) = Blake2b.hash256.hash(b).hex
      val key = get(LavProver.publicKeyObject(params)(hex(seed)))
      val (output, proof) = get(LavProver.vrfProve(params)(hex(seed), hex(message), hex(coins)))
      assertEquals(digest(key), keyDigest, seed)
      assertEquals(digest(output), outputDigest, seed)
      assertEquals(digest(proof), proofDigest, seed)
    }
  }

  test("the Bernoulli coin's constant (1 + 1/288) / ln 2 is the binary64 Go folds") {
    // printed by the probe: math.Float64bits of the constant expression of sampler_gaussian.go:156
    assertEquals(java.lang.Double.doubleToRawLongBits(LavGaussian.Mu), 0x3ff729cc1668ff02L)
  }

  test("a seed or coins of another size than 32 bytes: malformed") {
    val ok = Bytes.wrap(Array.fill[Byte](32)(1))
    val key = LavProver.provingKey(params, ok).getOrElse(fail("a 32-byte seed"))
    List(Bytes.empty, Bytes.wrap(Array.fill[Byte](31)(1)), Bytes.wrap(Array.fill[Byte](33)(1)))
      .foreach { bad =>
        assertEquals(LavProver.publicKeyObject(params)(bad), Left(PqShim.Failure.Malformed))
        assertEquals(LavProver.vrfProve(params)(bad, ok, ok), Left(PqShim.Failure.Malformed))
        assertEquals(LavProver.vrfProve(params)(ok, ok, bad), Left(PqShim.Failure.Malformed))
        assertEquals(
          LavProver.vrfProveKey(params, key, ok, bad),
          Left(PqShim.Failure.Malformed),
          s"${bad.size} bytes of coins, the key made"
        )
      }
  }

  test("the library refuses the seeds the JVM refuses") {
    val shim = library
    List(Bytes.empty, Bytes.wrap(Array.fill[Byte](31)(1)), Bytes.wrap(Array.fill[Byte](33)(1)))
      .foreach { bad =>
        assertEquals(shim.vrfPublicKeyObject(bad.toArray), LavProver.publicKeyObject(params)(bad))
        assertEquals(
          shim.vrfProve(bad.toArray, bad),
          LavProver.vrfProve(params)(bad, bad, Bytes.wrap(Array.fill[Byte](32)(1)))
        )
      }
  }

  test(
    "a JVM VRF key: the library's key object and outputs, proofs both verify, its calls counted"
  ) {
    val shim = library
    val network = JvmVerifier(setup)
    val seed = Array.fill[Byte](32)(7)
    val key = get(JvmVrfKey.fromSeed(network, seed))
    val theirs = get(PqVrfKey.fromSeed(shim, seed))
    val messages = Vector(Bytes.empty, Bytes.wrap(Array.fill[Byte](32)(1)), hex("0c0b3bc95f4b"))
    assertEquals(key.publicKey, theirs.publicKey)
    messages.foreach { m =>
      val output = get(key.output(m))
      assertEquals(output, get(theirs.output(m)))
      val proved = get(key.prove(m))
      assertEquals(proved.output, output)
      assertEquals(shim.vrfVerify(key.publicKey, m, output, proved.proof), Right(true))
      assertEquals(network.vrfVerify(key.publicKey, m, output, proved.proof), Right(true))
    }
    // the coins are drawn afresh: another proof of the same output, which verifies as well
    val again = get(key.prove(messages(1)))
    assertNotEquals(again.proof, get(key.prove(messages(1))).proof)
    assertEquals(shim.vrfVerify(key.publicKey, messages(1), again.output, again.proof), Right(true))
    assert(key.sameKey(get(JvmVrfKey.fromSeed(network, seed))))
    assert(!key.sameKey(theirs))
    assertEquals(
      JvmVrfKey.fromSeed(network, Array.fill[Byte](31)(7)).map(_.publicKey),
      Left(PqVrfKey.Failure.SeedLength(31))
    )
    network.calls.stats[cats.effect.IO].map { stats =>
      val calls = stats.toMap
      assertEquals(calls(JvmOperation.VrfPublicKey), 2L)
      assertEquals(calls(JvmOperation.VrfOutput), messages.size.toLong)
      assertEquals(calls(JvmOperation.VrfProve), messages.size.toLong + 2)
      assertEquals(calls(JvmOperation.VrfVerify), messages.size.toLong)
      key.forget()
      assertEquals(key.output(messages(0)), Left(PqVrfKey.Failure.Forgotten))
      assertEquals(key.prove(messages(0)), Left(PqVrfKey.Failure.Forgotten))
      assertEquals(key.toBytes, Bytes.wrap(new Array[Byte](32)))
      assert(!key.sameKey(key))
    }
  }

  test("a JVM VRF key whose random source throws: that proof is refused, typed, and no other") {
    val thrown = new java.security.ProviderException("no entropy")
    val failing = new java.security.SecureRandom:
      override def nextBytes(out: Array[Byte]): Unit = throw thrown
    val seed = Array.fill[Byte](32)(7)
    val key = get(JvmVrfKey.drawingFrom(jvm, seed, failing))
    val m = Bytes.wrap(Array.fill[Byte](32)(1))
    assertEquals(key.prove(m), Left(PqVrfKey.Failure.Entropy(thrown)))
    // the output needs no coins
    assertEquals(key.output(m), get(JvmVrfKey.fromSeed(jvm, seed)).output(m))
  }

  private def bytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(l => Bytes.wrap(l.toArray))
  private val message: Gen[Bytes] =
    Gen.frequency(1 -> Gen.const(0), 4 -> Gen.const(32), 1 -> Gen.choose(1, 300)).flatMap(bytes)

  /** The key object, output and proof object the library made for a seed and a message. */
  final private case class Proved(key: Bytes, output: Bytes, proof: Bytes)

  private def proved(shim: PqShim.Network, seed: Bytes, m: Bytes): Proved =
    val (output, proof) = get(shim.vrfProve(seed.toArray, m))
    Proved(get(shim.vrfPublicKeyObject(seed.toArray)), output, proof)

  property("the JVM's key object and output are the library's, and its proof verifies in both") {
    val shim = library
    Prop.forAll(bytes(32), message, bytes(32)) { (seed, m, coins) =>
      val theirs = proved(shim, seed, m)
      val (output, proof) = get(LavProver.vrfProve(params)(seed, m, coins))
      assertEquals(get(LavProver.publicKeyObject(params)(seed)), theirs.key)
      assertEquals(output, theirs.output)
      assertEquals(shim.vrfVerify(theirs.key, m, output, proof), Right(true))
      assertEquals(jvm.vrfVerify(theirs.key, m, output, proof), Right(true))
    }
  }
