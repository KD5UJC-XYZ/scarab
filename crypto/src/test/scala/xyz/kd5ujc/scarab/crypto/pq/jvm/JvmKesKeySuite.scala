// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.IO
import munit.CatsEffectSuite
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.{
  PqKesKey,
  PqKesScheme,
  PqObject,
  PqShim,
  PqShimLibrary,
  VrfParamsSeed
}

/** The JVM's KES signing key ([[JvmKesKey]], [[SumKesSigning]]) against the library's
  * ([[PqKesKey]], gouroboros 21e6ecb575's `SumScheme` through `native/pqshim`), both over the
  * library's FN-DSA-512 leaf ([[FnDsaLeafSigner.Library]]), on key files the library generates from
  * 20 seeds in each of the network's two schemes: the same data from a seed, the same root key from
  * a file, the same data at every period of the 64, and at each a signature of the scheme's size
  * that the JVM's verifier and the library's accept at that period only, whether the key was
  * evolved there or read there from a file. Skipped where the library is not built.
  */
class JvmKesKeySuite extends CatsEffectSuite:
  import PqKesKey.Failure

  // The sweeps make some thirty thousand FN-DSA key derivations in the library, every one the
  // work the reference's own key does over the 64 periods; the longer bound is for that work,
  // and no test here passes or fails by its time.
  override def munitIOTimeout: FiniteDuration = 20.minutes

  private val network = ResourceSuiteLocalFixture(
    "pq-library",
    PqShimLibrary.network(
      VrfParamsSeed.fromBytes(Bytes.wrap(new Array[Byte](32))).getOrElse(fail("not 32 bytes"))
    )
  )
  override def munitFixtures = List(network)

  private def library: PqShim.Network =
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    network().fold(why => fail(why.toString), identity)

  private def get[A](e: Either[PqShim.Failure, A]): A = e.fold(f => fail(f.toString), identity)
  private def made[A](e: Either[Failure, A]): A = e.fold(f => fail(f.toString), identity)

  private val schemes = List(PqKesScheme.HashedCompactSum6FnDsa512, PqKesScheme.Sum6FnDsa512)
  private val periods = 0 until PqKesKey.Periods

  /** The seeds of the suite's key files: Blake2b-256 of a label and the index. */
  private val seeds: Vector[Bytes] =
    Vector.tabulate(20)(i =>
      Blake2b.hash256.hash(Bytes.wrap(s"scarab jvm kes key $i".getBytes("UTF-8")))
    )

  private def message(period: Int): Bytes = Bytes(Vector.tabulate(100)(i => (period + i).toByte))

  /** The key file's data of `seed` in `scheme`, as the library generates it. */
  private def file(network: PqShim.Network, scheme: PqKesScheme, seed: Bytes): Bytes =
    get(network.shim.kesKeyGenerate(scheme, seed))

  private def withKeys(name: String)(
      body: (PqShim.Network, FnDsaLeafSigner, JvmCalls) => Unit
  )(using munit.Location): Unit =
    test(name) {
      val found = library
      IO.blocking(body(found, FnDsaLeafSigner.Library(found.shim), new JvmCalls))
    }

  withKeys("the data of a seed are the library's, and the root key of a file is the library's") {
    (network, leaf, calls) =>
      for
        scheme <- schemes
        (seed, index) <- seeds.zipWithIndex
      do
        val clue = s"$scheme, seed $index"
        val data = file(network, scheme, seed)
        assertEquals(SumKesSigning.keySize(SumKes.Construction.of(scheme)), data.size, clue)
        assertEquals(data.size, PqKesKey.keyBytes(scheme), clue)
        val generated = made(SumKesSigning.generate(scheme, leaf, seed))
        assertEquals(Bytes.fromArray(generated.data), data, clue)
        val theirs = made(PqKesKey.stored(network, scheme, 0, data.toArray))
        val ours = made(JvmKesKey.stored(calls, leaf, scheme, 0, data.toArray))
        assertEquals(generated.root, theirs.verificationKey, clue)
        assertEquals(ours.verificationKey, theirs.verificationKey, clue)
        assertEquals(ours.verificationKey.size, 32, clue)
        assertEquals(ours.period, 0, clue)
        assertEquals(ours.toBytes, data, clue)
        generated.erase()
  }

  /** At every period: the JVM's key and the library's hold the same data; the JVM's signature is a
    * signature object of the scheme, of its size, which the JVM's verifier and the library's accept
    * at the period and refuse at the next one; and the key the file of that period reads as holds
    * the same data and signs alike. At the last period the key does not evolve.
    */
  private def sweep(
      network: PqShim.Network,
      leaf: FnDsaLeafSigner,
      calls: JvmCalls,
      scheme: PqKesScheme,
      seed: Bytes,
      clue: String
  ): Unit =
    val data = file(network, scheme, seed)
    val theirs = made(PqKesKey.stored(network, scheme, 0, data.toArray))
    val ours = made(JvmKesKey.stored(calls, leaf, scheme, 0, data.toArray))
    val root = theirs.verificationKey
    val size = SumKes.signatureSize(scheme)
    periods.foreach { period =>
      val at = s"$clue, period $period"
      assertEquals(made(ours.evolveTo(period)), (), at)
      assertEquals(made(theirs.evolveTo(period)), (), at)
      assertEquals(ours.period, period, at)
      assertEquals(ours.toBytes, theirs.toBytes, at)
      val read = made(JvmKesKey.stored(calls, leaf, scheme, period, theirs.toBytes.toArray))
      assertEquals(read.verificationKey, root, at)
      assertEquals(read.period, period, at)
      assert(read.sameMaterial(ours), at)
      List("evolved" -> ours, "read" -> read).foreach { (how, key) =>
        val m = message(period)
        val signature = made(key.sign(m))
        val obj = PqObject.kesSignature(signature).getOrElse(fail(s"$at, $how: no KES object"))
        assertEquals(obj.algorithm, scheme.algorithm, s"$at, $how")
        assertEquals(obj.body.size, size, s"$at, $how")
        assertEquals(Signatures.kesVerifyObject(root, period.toLong, m, signature), Right(true))
        assertEquals(SumKes.verify(scheme, root, period.toLong, m, obj.body), Right(true))
        assertEquals(network.kesVerifyObject(root, period.toLong, m, signature), Right(true))
        val other = ((period + 1) % PqKesKey.Periods).toLong
        assertEquals(Signatures.kesVerifyObject(root, other, m, signature), Right(false))
        assertEquals(network.kesVerifyObject(root, other, m, signature), Right(false))
        assertEquals(
          network.kesVerifyObject(root, period.toLong, message(other.toInt), signature),
          Right(false)
        )
      }
      read.forget()
    }
    // the last period's key is exhausted: the library's evolution refuses it, and so does each key
    val last = theirs.toBytes.toArray
    assertEquals(
      network.shim.kesKeyUpdate(scheme, 63, last).left.toOption,
      Some(PqShim.Failure.Malformed)
    )
    assertEquals(ours.evolveTo(64), Left(Failure.PeriodOutOfRange(64)), clue)
    assertEquals(theirs.evolveTo(64), Left(Failure.PeriodOutOfRange(64)), clue)
    val exhausted = made(SumKesSigning.stored(scheme, leaf, 63, last))
    assertEquals(
      SumKesSigning.evolved(scheme, leaf, exhausted).left.toOption,
      Some(Failure.PeriodOutOfRange(64)),
      clue
    )
    assertEquals(ours.period, 63, clue)
    assertEquals(ours.toBytes, theirs.toBytes, clue)
    exhausted.erase()
    ours.forget()
    theirs.forget()

  withKeys("the network's scheme: every period of 20 key files, evolved and read") {
    (network, leaf, calls) =>
      val scheme = PqKesScheme.HashedCompactSum6FnDsa512
      seeds.zipWithIndex.foreach((seed, index) =>
        sweep(network, leaf, calls, scheme, seed, s"$scheme, seed $index")
      )
  }

  withKeys("the plain scheme: every period of 20 key files, evolved and read") {
    (network, leaf, calls) =>
      val scheme = PqKesScheme.Sum6FnDsa512
      seeds.zipWithIndex.foreach((seed, index) =>
        sweep(network, leaf, calls, scheme, seed, s"$scheme, seed $index")
      )
  }

  /** The text `key` writes for its file, read out of the native memory it is handed in. */
  private def envelope(key: xyz.kd5ujc.scarab.crypto.kes.KesSigningKey): Bytes =
    key.envelope { buffer =>
      val out = new Array[Byte](buffer.remaining)
      buffer.get(out)
      Bytes.wrap(out)
    }

  withKeys(
    "the key evolves forward only, copies, writes the library's file, is erased, and refuses what the library's key refuses"
  ) { (network, leaf, calls) =>
    schemes.foreach { scheme =>
      val m = message(0)
      val data = file(network, scheme, seeds(0))
      val theirs = made(PqKesKey.stored(network, scheme, 0, data.toArray))
      val key = made(JvmKesKey.stored(calls, leaf, scheme, 0, data.toArray))
      assertEquals(envelope(key), envelope(theirs), s"$scheme")
      val first = made(key.sign(m))
      // FN-DSA signs with fresh randomness: the same key and message, another signature
      assertNotEquals(made(key.sign(m)), first, s"$scheme")
      val kept = key.copy
      assertEquals(key.evolveTo(2), Right(()))
      assertEquals(theirs.evolveTo(2), Right(()))
      assertEquals(key.period, 2)
      assertEquals(kept.period, 0)
      assert(!key.sameMaterial(kept), s"$scheme")
      assertEquals(envelope(key), envelope(theirs), s"$scheme")
      assertEquals(key.evolveTo(1), Left(Failure.PeriodOutOfRange(1)))
      assertEquals(theirs.evolveTo(1), Left(Failure.PeriodOutOfRange(1)))
      assertEquals(key.evolveTo(64), Left(Failure.PeriodOutOfRange(64)))
      assertEquals(key.evolveTo(-1), Left(Failure.PeriodOutOfRange(-1)))
      // the copy evolves on its own to the same key
      assertEquals(kept.evolveTo(2), Right(()))
      assert(kept.sameMaterial(key), s"$scheme")
      // a key of the other implementation is not compared
      assert(!key.sameMaterial(theirs), s"$scheme")
      key.forget()
      assert(key.isForgotten)
      assertEquals(key.sign(m), Left(Failure.Forgotten))
      assertEquals(key.evolveTo(3), Left(Failure.Forgotten))
      assertEquals(key.toBytes, Bytes(Vector.fill(data.size)(0.toByte)))
      assert(!key.sameMaterial(kept), s"$scheme")
      assert(key.copy.isForgotten)
      assert(!kept.isForgotten)
      // the refusals of a file's data, as the library's key refuses them
      val other = schemes.filterNot(_ == scheme).head
      List(
        (other, BigInt(0), data),
        (scheme, BigInt(64), data),
        (scheme, BigInt(-1), data),
        (scheme, BigInt(0), data.take(data.size - 1))
      ).foreach { (as, period, bytes) =>
        assertEquals(
          JvmKesKey.stored(calls, leaf, as, period, bytes.toArray).left.toOption,
          PqKesKey.stored(network, as, period, bytes.toArray).left.toOption,
          s"$scheme as $as at $period, ${bytes.size} bytes"
        )
        assert(JvmKesKey.stored(calls, leaf, as, period, bytes.toArray).isLeft)
      }
      kept.forget()
      theirs.forget()
    }
  }

  test("the JVM's key counts its reads, signatures and evolutions") {
    val network = library
    val leaf = FnDsaLeafSigner.Library(network.shim)
    val calls = new JvmCalls
    val scheme = PqKesScheme.HashedCompactSum6FnDsa512
    for
      _ <- IO.blocking {
        val key =
          made(JvmKesKey.stored(calls, leaf, scheme, 0, file(network, scheme, seeds(1)).toArray))
        made(key.sign(message(0)))
        made(key.evolveTo(5))
        made(key.sign(message(5)))
        key.forget()
        assertEquals(key.sign(message(5)), Left(Failure.Forgotten))
      }
      counted <- calls.stats[IO].map(_.toMap)
    yield
      assertEquals(counted(JvmOperation.KesKeyRoot), 1L)
      assertEquals(counted(JvmOperation.KesKeySign), 2L)
      assertEquals(counted(JvmOperation.KesKeyUpdate), 5L)
      assertEquals(counted(JvmOperation.KesVerify), 0L)
  }
