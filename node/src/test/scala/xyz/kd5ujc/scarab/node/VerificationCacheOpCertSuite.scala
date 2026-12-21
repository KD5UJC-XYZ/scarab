// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.crypto.kes.Sum6Kes
import xyz.kd5ujc.scarab.ledger.{Header, OCertError, ProviderDefect, Verdicts}
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.node.read.ChainRead.given

/** The operational certificate verdicts of the verification cache, which are shared as the VRF
  * answers are ([[VerificationCacheVrfSuite]]): one header's certificate is asked about by the
  * header-first validation of every peer that sends it and by its block, at once or later, and the
  * cache computes the verdict once for all of them, always the one [[Verdicts.Direct]] gives. An
  * ask that finds the verdict being computed waits for it, and its check is reused work
  * ([[HeaderWork]]), as is one of two checks that begin at once; the verdict stays after its
  * block's ask; a map past its count drops its older half; a provider defect is never handed to
  * another ask, nor counted as reused work; a computation that fails leaves the verdict to the next
  * ask; a warming never waits.
  */
class VerificationCacheOpCertSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: FiniteDuration = 60.seconds

  private lazy val forged: ForgedChain =
    ForgedChain.forge(0 until 40, epoch = 0).unsafeRunSync()(using munitIORuntime)

  private val index = 10
  private val config = ForgedChain.config

  private type Verdict = Either[OCertError | ProviderDefect, Unit]

  private def direct(i: Int): Verdict =
    Verdicts.Direct.opCert(forged.headers(i), config.slotsPerKesPeriod, config.maxKesEvolutions)

  private val boom = new IllegalStateException("provider broke")
  private val defect: Verdict = Left(ProviderDefect.Kes(Sum6Kes.Failure.Defect(boom)))

  /** The real verifiers, counting the certificate questions; the first one waits for `release` (at
    * most ten seconds, `waitedOut` set where it was not released) after saying `entered`, then
    * answers `first`, or the real verifier's answer where `first` is None.
    */
  private final class Provider(first: Option[() => Verdict] = None) extends Verdicts:
    export Verdicts.Direct.{keyHash, praosVrf, takePrepared, tpraosVrf, witness}
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val waitedOut = new AtomicBoolean(false)
    private val counted = new AtomicInteger(0)
    def calls: Int = counted.get
    def opCert(
        header: Header.Shelley,
        slotsPerKesPeriod: BigInt,
        maxKesEvolutions: BigInt
    ): Verdict =
      if counted.getAndIncrement() == 0 then
        entered.countDown()
        if !release.await(10, TimeUnit.SECONDS) then waitedOut.set(true)
        first.fold(Verdicts.Direct.opCert(header, slotsPerKesPeriod, maxKesEvolutions))(_())
      else Verdicts.Direct.opCert(header, slotsPerKesPeriod, maxKesEvolutions)

  /** A provider whose first question does not wait. */
  private def immediate(first: Option[() => Verdict] = None): Provider =
    val p = Provider(first)
    p.release.countDown()
    p

  /** The cache's word that an ask found the certificate verdict another ask put, counted down on
    * `latch`.
    */
  private def saying(latch: CountDownLatch): VerificationCache.Check => Unit =
    case VerificationCache.Check.OpCert => latch.countDown()
    case VerificationCache.Check.Vrf    => ()

  private def headerAsk(cache: VerificationCache, i: Int): Verdict =
    cache.forHeaders.opCert(forged.headers(i), config.slotsPerKesPeriod, config.maxKesEvolutions)

  private def blockAsk(cache: VerificationCache, i: Int): Verdict =
    cache.opCert(forged.headers(i), config.slotsPerKesPeriod, config.maxKesEvolutions)

  private def work(cache: VerificationCache, i: Int): HeaderWork =
    cache.headerWork(forged.headers(i), config)

  /** The first ask, header-first, started and computing; what a check that begins then does
    * ([[HeaderWork]]), read; then `second` started, and `joined` said by the cache when it finds
    * the first's verdict. Both answers once `release` is let go, the first's as an attempt; the
    * latch released in any case.
    */
  private def overlapping(
      provider: Provider,
      joined: CountDownLatch,
      cache: VerificationCache,
      second: VerificationCache => Verdict
  ): IO[(Boolean, HeaderWork, Either[Throwable, Verdict], Verdict)] =
    (for
      first <- IO.blocking(headerAsk(cache, index)).attempt.start
      entered <- IO.blocking(provider.entered.await(10, TimeUnit.SECONDS))
      during <- IO(work(cache, index))
      next <- IO.blocking(second(cache)).start
      met <- IO.blocking(joined.await(10, TimeUnit.SECONDS))
      _ <- IO(provider.release.countDown())
      a <- first.joinWithNever
      b <- next.joinWithNever
    yield (entered && met, during, a, b))
      .guarantee(IO(provider.release.countDown()) *> IO(cache.shutdown()))

  test("the questions are real: the header's operational certificate verifies") {
    assertEquals(direct(index), Right(()))
  }

  test(
    "a second peer's ask finds the verdict being computed and waits: reused work, one computation"
  ) {
    val provider = Provider()
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    val before = work(cache, index)
    overlapping(provider, joined, cache, headerAsk(_, index)).map { (overlapped, during, a, b) =>
      assert(overlapped, "the second ask found the first's verdict while it was computed")
      assertEquals(before, HeaderWork.Verified)
      assertEquals(during, HeaderWork.Reused)
      assertEquals(a, Right(direct(index)))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 1)
      assert(!provider.waitedOut.get)
    }
  }

  test("two measured checks that begin before either asks are one verified and one reused") {
    val provider = immediate()
    val cache = VerificationCache.unsafe(2, provider)
    val check = cache.headerCheck[IO](forged.headers(index), config)
    (for
      // two peers' checks of the header, both begun before either asked for the verdict
      both <- check.use(first => check.use(second => IO.pure((first, second))))
      // neither asked: no verdict is there and no check is under way, so the next one verifies
      after <- check.use(IO.pure)
      _ <- IO(headerAsk(cache, index))
      kept <- check.use(IO.pure)
    yield
      assertEquals(both, (HeaderWork.Verified, HeaderWork.Reused))
      assertEquals(after, HeaderWork.Verified)
      assertEquals(kept, HeaderWork.Reused)
      assertEquals(provider.calls, 1)
    ).guarantee(IO(cache.shutdown()))
  }

  test("the block's ask finds the verdict being computed and waits: one computation") {
    val provider = Provider()
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    overlapping(provider, joined, cache, blockAsk(_, index)).map { (overlapped, _, a, b) =>
      assert(overlapped, "the block's ask found the header's verdict while it was computed")
      assertEquals(a, Right(direct(index)))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 1)
      assertEquals(cache.opCertStats.toString, "1/1")
    }
  }

  test("the verdict stays after its block's ask: a later peer's header-first ask reuses it") {
    val provider = immediate()
    val cache = VerificationCache.unsafe(2, provider)
    val first = blockAsk(cache, index)
    val after = work(cache, index)
    val answers = Vector(first, headerAsk(cache, index), blockAsk(cache, index))
    cache.shutdown()
    assertEquals(answers, Vector.fill(3)(direct(index)))
    assertEquals(after, HeaderWork.Reused)
    assertEquals(provider.calls, 1)
    assertEquals(cache.opCertStats.toString, "1/2")
  }

  test("a map past its count drops its older half at the next ask and keeps the newer") {
    val provider = immediate()
    val bounds = VerificationCache.Bounds.Default.copy(verdicts = 4)
    val cache = VerificationCache.unsafe(2, provider, bounds = bounds)
    val headers = index until index + 5
    val first = headers.map(headerAsk(cache, _))
    val full = cache.held.headers
    val asked = provider.calls
    // the next ask drops the older three: the two newest are there, the oldest is computed again
    val newer = (index + 3 until index + 5).map(headerAsk(cache, _))
    val halved = cache.held.headers
    val afterNewer = provider.calls
    val oldest = headerAsk(cache, index)
    cache.shutdown()
    assertEquals(first.toVector, headers.toVector.map(direct))
    assertEquals(newer.toVector, (index + 3 until index + 5).toVector.map(direct))
    assertEquals(oldest, direct(index))
    assertEquals(full, 5)
    assertEquals(halved, 2)
    assertEquals(asked, 5)
    assertEquals(afterNewer, 5)
    assertEquals(provider.calls, 6)
  }

  test("another ask's provider defect is not handed over: the ask that waited computes its own") {
    val provider = Provider(Some(() => defect))
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    overlapping(provider, joined, cache, blockAsk(_, index)).map { (overlapped, _, a, b) =>
      assert(overlapped, "the block's ask found the header's verdict while it was computed")
      // the first ask meets its own defect, the second asks the provider itself, and its verdict
      // stays: a third ask computes nothing
      assertEquals(a, Right(defect))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 2)
      assertEquals(headerAsk(cache, index), direct(index))
      assertEquals(provider.calls, 2)
    }
  }

  test("a defect is not reused work: the check after a warming that met one verifies") {
    val provider = immediate(Some(() => defect))
    val cache = VerificationCache.unsafe(2, provider)
    (for
      told <- Ref.of[IO, Vector[HeaderWork]](Vector.empty)
      measured = Some((work: HeaderWork, _: FiniteDuration) => told.update(_ :+ work))
      _ <- cache.warmHeaders[IO](
        Vector(forged.headers(index)),
        forged.states(index - 1).protocol,
        config,
        measured
      )
      afterDefect <- IO(work(cache, index))
      answer <- IO(headerAsk(cache, index))
      afterVerdict <- IO(work(cache, index))
      works <- told.get
    yield
      assertEquals(works, Vector(HeaderWork.Verified))
      assertEquals(afterDefect, HeaderWork.Verified)
      assertEquals(answer, direct(index))
      assertEquals(afterVerdict, HeaderWork.Reused)
      assertEquals(provider.calls, 2)
    ).guarantee(IO(cache.shutdown()))
  }

  test(
    "a computation that fails leaves the verdict to the next ask: the ask that waited computes"
  ) {
    val provider = Provider(Some(() => (throw boom): Verdict))
    val joined = new CountDownLatch(1)
    val cache = VerificationCache.unsafe(2, provider, joined = saying(joined))
    overlapping(provider, joined, cache, blockAsk(_, index)).map { (overlapped, _, a, b) =>
      assert(overlapped, "the block's ask found the header's verdict while it was computed")
      assertEquals(a, Left(boom))
      assertEquals(b, direct(index))
      assertEquals(provider.calls, 2)
    }
  }

  test("a warming does not wait for a verdict another ask is computing, and is told reused work") {
    val provider = Provider()
    val cache = VerificationCache.unsafe(2, provider)
    (for
      told <- Ref.of[IO, Vector[HeaderWork]](Vector.empty)
      measured = Some((work: HeaderWork, _: FiniteDuration) => told.update(_ :+ work))
      first <- IO.blocking(headerAsk(cache, index)).start
      entered <- IO.blocking(provider.entered.await(10, TimeUnit.SECONDS))
      _ <- cache.warmHeaders[IO](
        Vector(forged.headers(index)),
        forged.states(index - 1).protocol,
        config,
        measured
      )
      // the warming has returned while the first ask still computes: it did not wait for it
      stillComputing <- IO(provider.release.getCount == 1)
      _ <- IO(provider.release.countDown())
      a <- first.joinWithNever
      works <- told.get
    yield (entered, stillComputing, a, works))
      .guarantee(IO(provider.release.countDown()) *> IO(cache.shutdown()))
      .map { (entered, stillComputing, a, works) =>
        assert(entered)
        assert(stillComputing)
        assert(!provider.waitedOut.get)
        assertEquals(a, direct(index))
        assertEquals(works, Vector(HeaderWork.Reused))
        assertEquals(provider.calls, 1)
      }
  }
