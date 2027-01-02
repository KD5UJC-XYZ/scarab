// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.ledger.{Prepared, ProviderDefect, Verdicts}
import xyz.kd5ujc.scarab.crypto.witness.VerificationError
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.era.{BlockBody, EraBlockBody, TxLevel}
import xyz.kd5ujc.scarab.ledger.era.rules.ShelleyUtxow
import xyz.kd5ujc.scarab.ledger.state.EraTag

/** The cache is memoisation: whatever was warmed, whatever order and however often it is asked, a
  * [[VerificationCache]] answers exactly as [[Verdicts.Direct]]. Two instances never share
  * anything, so tests isolate their caches.
  */
class VerificationCacheSuite extends ScalaCheckSuite:
  private val fixtures = Path.of("fixtures/eras")
  private val setup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixtures.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private val raws: Vector[Bytes] =
    Files
      .readAllLines(fixtures.resolve("blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))

  private val prepared: Vector[Prepared] =
    raws.flatMap(NodeRules.decodeShelley(_, setup.layout))

  /** Every witness check of a block the rules ask for, key and bootstrap witnesses alike: a block
    * read into its era's types as its era's UTXOW asks (`verifiedWitsAsked`), as the cache warms
    * them.
    */
  private def checksOf(p: Prepared): Vector[(Bytes, Bytes, Bytes)] = p match
    case Prepared.Shelley(read) => asked(read.block.blockBody)
    case Prepared.Allegra(read) => asked(read.block.blockBody)
    case Prepared.Mary(read)    => asked(read.block.blockBody)
    case Prepared.Alonzo(read)  => read.block.toOption.toVector.flatMap(b => asked(b.blockBody))
    case Prepared.Babbage(read) => read.block.toOption.toVector.flatMap(b => asked(b.blockBody))
    case Prepared.Conway(read)  => read.block.toOption.toVector.flatMap(b => asked(b.blockBody))

  /** The witness checks the era's UTXOW asks of the transactions of `body` (`verifiedWitsAsked`).
    */
  private def asked[E <: EraTag](body: BlockBody[E])(using
      bb: EraBlockBody[E]
  ): Vector[(Bytes, Bytes, Bytes)] =
    val t = bb.txOf
    bb.txSeqBlockBody(body)
      .flatMap(tx =>
        ShelleyUtxow
          .verifiedWitsAsked[E, TxLevel.Top](tx)(using t, t.bodyOf.top)
          .map(c => (c.vkey, c.signature, c.message))
      )

  private val witnesses: Vector[(Bytes, Bytes, Bytes)] = prepared.flatMap(checksOf)

  private def flip(b: Bytes): Bytes =
    Bytes(b.value.updated(0, (b.value.head ^ 1).toByte))

  test("the fixtures contain blocks and witnesses to check") {
    assert(prepared.nonEmpty)
    assert(witnesses.nonEmpty)
  }

  property("verdicts are identical with and without a cache, whichever blocks were warmed") {
    forAll(Gen.someOf(raws.indices)) { warmed =>
      val cache = VerificationCache.unsafe(2)
      cache.warm[IO](warmed.toVector.map(raws), setup.praos, 2).unsafeRunSync()
      val witnessesAgree = witnesses.forall { (k, s, m) =>
        // valid triples, then forged ones (a flipped bit in the signature or the message)
        Seq((k, s, m), (k, flip(s), m), (k, s, flip(m))).forall { (k2, s2, m2) =>
          cache.witness(k2, s2, m2) == Verdicts.Direct.witness(k2, s2, m2)
        }
      }
      val headersAgree = prepared.forall { p =>
        val h = p.envelope.header
        val g = setup.praos
        cache.opCert(h, g.slotsPerKesPeriod, g.maxKesEvolutions) ==
          Verdicts.Direct.opCert(h, g.slotsPerKesPeriod, g.maxKesEvolutions)
      }
      val hashesAgree =
        witnesses.forall((k, _, _) => cache.keyHash(k) == Verdicts.Direct.keyHash(k))
      cache.shutdown()
      Prop(witnessesAgree && headersAgree && hashesAgree)
    }
  }

  property(
    "the jobs of a batch are split in order, none lost, none twice, into chunks of 8 or more"
  ) {
    forAll(Gen.choose(0, 20000), Gen.choose(1, 64)) { (n, parallelism) =>
      val jobs = Vector.range(0, n)
      val chunks = VerificationCache.unsafe(1).chunked(jobs, parallelism)
      Prop(
        chunks.flatten == jobs &&
          chunks.dropRight(1).forall(_.size >= 8) &&
          (n == 0 || chunks.size <= parallelism * 4 || chunks.head.size == 8)
      )
    }
  }

  test(
    "a batch with many witnesses is verified across threads and every verdict is the serial one"
  ) {
    val cache = VerificationCache.unsafe(4)
    // the same blocks several times over: more checks than one chunk, and repeated keys
    val batch = Vector.fill(10)(raws).flatten
    cache.warm[IO](batch, setup.praos, 4).unsafeRunSync()
    assert(
      witnesses.forall((k, s, m) => cache.witness(k, s, m) == Verdicts.Direct.witness(k, s, m))
    )
    assert(prepared.forall(p => cache.takePrepared(p.envelope.header.hash).isDefined))
    cache.shutdown()
  }

  test("warming a block again verifies none of its witnesses again") {
    val cache = VerificationCache.unsafe(2)
    cache.warm[IO](raws, setup.praos, 2).unsafeRunSync()
    val computed = cache.warmedStats.misses.sum
    assert(computed >= witnesses.distinct.size.toLong)
    assertEquals(cache.warmedStats.hits.sum, 0L)
    // the same blocks again, as a second peer's batch or a range fetched again would be: every
    // verdict is found, none is computed
    cache.warm[IO](raws, setup.praos, 2).unsafeRunSync()
    assertEquals(cache.warmedStats.misses.sum, computed)
    assertEquals(cache.warmedStats.hits.sum, computed)
    assertEquals(cache.warmedStats.toString, s"$computed/${2 * computed}")
    // and what was kept is still the serial verdict
    assert(
      witnesses.forall((k, s, m) => cache.witness(k, s, m) == Verdicts.Direct.witness(k, s, m))
    )
    cache.shutdown()
  }

  test("a warmed verdict is consumed once and an independent cache never sees it") {
    val a = VerificationCache.unsafe(2)
    val b = VerificationCache.unsafe(2)
    a.warm[IO](raws, setup.praos, 2).unsafeRunSync()
    val (k, s, m) = witnesses.head
    assertEquals(a.witness(k, s, m), Right(true))
    assertEquals(a.witnessStats.toString, "1/1")
    assertEquals(a.witness(k, s, m), Right(true))
    assertEquals(a.witnessStats.toString, "1/2")
    assertEquals(b.witness(k, s, m), Right(true))
    assertEquals(b.witnessStats.toString, "0/1")
    a.shutdown()
    b.shutdown()
  }

  test("a witness defect met while warming is discarded: the validation asks and decides") {
    val defect = ProviderDefect.Ed25519(
      VerificationError.ImplementationFailure(new IllegalStateException("provider broke"))
    )
    val calls = new java.util.concurrent.atomic.AtomicInteger(0)
    // the real verifier, except that its first answer is a defect: it fails once, then succeeds
    val failsOnce = new Verdicts:
      export Verdicts.Direct.{keyHash, opCert, praosVrf, takePrepared, tpraosVrf}
      def witness(vkey: Bytes, signature: Bytes, message: Bytes): Either[ProviderDefect, Boolean] =
        if calls.getAndIncrement() == 0 then Left(defect)
        else Verdicts.Direct.witness(vkey, signature, message)
    val cache = VerificationCache.unsafe(2, failsOnce)
    cache.warm[IO](raws, setup.praos, 2).unsafeRunSync()
    // every check warming makes: vkey and bootstrap witnesses alike
    val distinct = prepared.flatMap(checksOf).distinct
    val warmed = calls.get
    assertEquals(warmed, distinct.size)
    // the validation reuses every verdict warming found and asks the provider for the one check
    // whose warming met the defect: its own answer decides
    val answers = distinct.map((k, s, m) => cache.witness(k, s, m))
    assertEquals(answers, distinct.map((k, s, m) => Verdicts.Direct.witness(k, s, m)))
    assertEquals(calls.get, warmed + 1)
    cache.shutdown()
  }

  test("the bounds by the post-quantum setting: the setting off keeps the counts as they were") {
    import xyz.kd5ujc.scarab.crypto.pq.{
      PqOpCerts,
      PqCrypto,
      PqKesScheme,
      VrfParamsSeed,
      PqPlutusBuiltins
    }
    import VerificationCache.Bounds
    val on = VrfParamsSeed
      .fromBytes(Bytes(Vector.fill(32)(1.toByte)))
      .fold(fail("a seed is 32 bytes"))(
        PqCrypto
          .Enabled(_, PqKesScheme.Sum6FnDsa512, PqOpCerts.InEveryHeader, PqPlutusBuiltins.Closed)
      )
    assertEquals(Bounds.of(PqCrypto.Disabled), Bounds(100000, 4096, 16384, 200000, None))
    assertEquals(Bounds.of(on), Bounds(8192, 4096, 4096, 8192, Some(4096)))
  }

  test("the hashes of verification keys are cleared at their count") {
    def key(i: Int) = Bytes(Vector.fill(32)(i.toByte))
    val cache =
      VerificationCache.unsafe(2, bounds = VerificationCache.Bounds.Default.copy(keyHashes = 2))
    val sizes = (1 to 9).toVector.map { i =>
      assertEquals(cache.keyHash(key(i)), Verdicts.Direct.keyHash(key(i)))
      cache.held.keyHashes
    }
    // a hash is kept after the count is looked at: one past it, then cleared
    assertEquals(sizes, Vector(1, 2, 3, 1, 2, 3, 1, 2, 3))
    val whole = VerificationCache.unsafe(2)
    (1 to 9).foreach(i => whole.keyHash(key(i)))
    assertEquals(whole.held.keyHashes, 9)
    cache.shutdown()
    whole.shutdown()
  }
