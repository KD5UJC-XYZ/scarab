// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.Praos
import xyz.kd5ujc.scarab.crypto.vrf.PraosVrfCertificate as Vrf
import xyz.kd5ujc.scarab.ledger.{HeaderVrf, Verdicts}
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.node.read.ChainRead.given

/** The VRF answers of the verification cache: one header's VRF proof is asked about by the
  * header-first validation of every peer that sends it and by its block, at once or later, and the
  * cache computes the answer once for all of them, always the one [[Verdicts.Direct]] gives. An ask
  * that finds the answer being computed waits for it; the answer stays after its block's ask; a
  * full map drops its older half; a provider defect is never handed to another ask; a computation
  * that fails leaves the answer to the next ask; a warming never waits.
  */
class VerificationCacheVrfSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: FiniteDuration = 60.seconds

  private lazy val forged: ForgedChain =
    ForgedChain.forge(0 until 40, epoch = 0).unsafeRunSync()(using munitIORuntime)

  private val index = 10

  /** The VRF question of the header at `i`: its input under the chain's epoch nonce, its key, proof
    * and output.
    */
  private def question(i: Int): (Vrf.Input, Bytes, Bytes, Bytes) =
    val h = forged.headers(i)
    val input = Praos
      .vrfInput(forged.states(i - 1).protocol.epochNonce, h.slot)
      .fold(e => fail(s"no VRF input: $e"), identity)
    h.vrf match
      case HeaderVrf.Praos(cert) => (input, h.vrfVkey, cert.proof, cert.output)
      case other                 => fail(s"a Praos header, not $other")

  private def direct(i: Int): Vrf.Result =
    val (input, vkey, proof, output) = question(i)
    Verdicts.Direct.praosVrf(input, vkey, proof, output)

  private val boom = new IllegalStateException("provider broke")

  /** The real verifiers, counting the VRF questions; the first one waits for `release` (at most ten
    * seconds, `waitedOut` set where it was not released) after saying `entered`, then answers
    * `first`, or the real verifier's answer where `first` is None.
    */
  private final class Provider(first: Option[() => Vrf.Result] = None) extends Verdicts:
    export Verdicts.Direct.{keyHash, opCert, takePrepared, tpraosVrf, witness}
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val waitedOut = new AtomicBoolean(false)
    private val counted = new AtomicInteger(0)
    def calls: Int = counted.get
    def praosVrf(input: Vrf.Input, vkey: Bytes, proof: Bytes, output: Bytes): Vrf.Result =
      if counted.getAndIncrement() == 0 then
        entered.countDown()
        if !release.await(10, TimeUnit.SECONDS) then waitedOut.set(true)
        first.fold(Verdicts.Direct.praosVrf(input, vkey, proof, output))(_())
      else Verdicts.Direct.praosVrf(input, vkey, proof, output)

  /** A provider whose first question does not wait. */
  private def immediate: Provider =
    val p = Provider()
    p.release.countDown()
    p

  /** The cache's word that an ask found the VRF answer another ask put, counted down on `latch`. */
  private def saying(latch: CountDownLatch): VerificationCache.Check => Unit =
    case VerificationCache.Check.Vrf    => latch.countDown()
    case VerificationCache.Check.OpCert => ()

  private def headerAsk(cache: VerificationCache, i: Int): Vrf.Result =
    val (input, vkey, proof, output) = question(i)
    cache.forHeaders.praosVrf(input, vkey, proof, output)

  private def blockAsk(cache: VerificationCache, i: Int): Vrf.Result =
    val (input, vkey, proof, output) = question(i)
    cache.praosVrf(input, vkey, proof, output)

  /** The first ask, header-first, started and computing, then the block's ask started once it is;
    * `joined` is said by the cache when the block's ask finds the first's answer. Both answers once
    * `release` is let go, the first's as an attempt; the latch released in any case.
    */
  private def overlapping(
      provider: Provider,
      joined: CountDownLatch,
      cache: VerificationCache
  ): IO[(Boolean, Either[Throwable, Vrf.Result], Vrf.Result)] =
    (for
      first <- IO.blocking(headerAsk(cache, index)).attempt.start
      entered <- IO.blocking(provider.entered.await(10, TimeUnit.SECONDS))
      second <- IO.blocking(blockAsk(cache, index)).start
      met <- IO.blocking(joined.await(10, TimeUnit.SECONDS))
      _ <- IO(provider.release.countDown())
      a <- first.joinWithNever
      b <- second.joinWithNever
    yield (entered && met, a, b))
      .guarantee(IO(provider.release.countDown()) *> IO(cache.shutdown()))

  test("the questions are real: the header's VRF certificate verifies") {
    direct(index) match
      case Vrf.Result.VerifiedCertificate(_) => ()
      case other                             => fail(s"unexpected $other")
  }

  test("an ask that finds the answer being computed waits for it: two asks, one computation") {
    val provider = Provider()
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    overlapping(provider, joined, cache).map { (overlapped, a, b) =>
      assert(overlapped, "the block's ask found the header's answer while it was computed")
      assertEquals(a, Right(direct(index)))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 1)
      assert(!provider.waitedOut.get)
    }
  }

  test("the answer stays after its block's ask: a later peer's header-first ask finds it") {
    val provider = immediate
    val cache = VerificationCache.unsafe(2, provider)
    val answers = Vector(blockAsk(cache, index), headerAsk(cache, index), blockAsk(cache, index))
    cache.shutdown()
    assertEquals(answers, Vector.fill(3)(direct(index)))
    assertEquals(provider.calls, 1)
    assertEquals(cache.vrfStats.toString, "1/2")
  }

  test("a full map drops its older half and keeps the newer") {
    val provider = immediate
    val bounds = VerificationCache.Bounds.Default.copy(vrfs = 4, vrfCeiling = Some(4))
    val cache = VerificationCache.unsafe(2, provider, bounds = bounds)
    val headers = index until index + 5
    val first = headers.map(headerAsk(cache, _))
    val held = cache.held.vrfs
    val asked = provider.calls
    // the three newest are there; the oldest was dropped and is computed again
    val newer = (index + 2 until index + 5).map(headerAsk(cache, _))
    val afterNewer = provider.calls
    val oldest = headerAsk(cache, index)
    cache.shutdown()
    assertEquals(first.toVector, headers.toVector.map(direct))
    assertEquals(newer.toVector, (index + 2 until index + 5).toVector.map(direct))
    assertEquals(oldest, direct(index))
    assertEquals(held, 3)
    assertEquals(asked, 5)
    assertEquals(afterNewer, 5)
    assertEquals(provider.calls, 6)
  }

  test("another ask's provider defect is not handed over: the ask that waited computes its own") {
    val defect = Vrf.Result.InternalFailure(boom)
    val provider = Provider(Some(() => defect))
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    overlapping(provider, joined, cache).map { (overlapped, a, b) =>
      assert(overlapped, "the block's ask found the header's answer while it was computed")
      // the first ask meets its own defect, the second asks the provider itself, and its verdict
      // stays: a third ask computes nothing
      assertEquals(a, Right(defect))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 2)
      assertEquals(headerAsk(cache, index), direct(index))
      assertEquals(provider.calls, 2)
    }
  }

  test("a computation that fails leaves the answer to the next ask: the ask that waited computes") {
    val provider = Provider(Some(() => (throw boom): Vrf.Result))
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    overlapping(provider, joined, cache).map { (overlapped, a, b) =>
      assert(overlapped, "the block's ask found the header's answer while it was computed")
      assertEquals(a, Left(boom))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 2)
    }
  }

  test("a warming does not wait for an answer another ask is computing") {
    val provider = Provider()
    val cache = VerificationCache.unsafe(2, provider)
    (for
      first <- IO.blocking(headerAsk(cache, index)).start
      entered <- IO.blocking(provider.entered.await(10, TimeUnit.SECONDS))
      _ <- cache.warmHeaders[IO](
        Vector(forged.headers(index)),
        forged.states(index - 1).protocol,
        forged.config
      )
      // the warming has returned while the first ask still computes: it did not wait for it
      stillComputing <- IO(provider.release.getCount == 1)
      _ <- IO(provider.release.countDown())
      a <- first.joinWithNever
    yield (entered, stillComputing, a))
      .guarantee(IO(provider.release.countDown()) *> IO(cache.shutdown()))
      .map { (entered, stillComputing, a) =>
        assert(entered)
        assert(stillComputing)
        assert(!provider.waitedOut.get)
        assertEquals(a, direct(index))
        assertEquals(provider.calls, 1)
      }
  }
