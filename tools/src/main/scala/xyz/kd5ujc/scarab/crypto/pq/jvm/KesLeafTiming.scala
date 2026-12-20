// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.{Clock, ExitCode, IO, IOApp}
import cats.syntax.all.*
import java.security.SecureRandom
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqShim
import xyz.kd5ujc.scarab.crypto.pq.jvm.MlDsa44Kes.{Derivation, Leaf, Randomness, SigningKey}
import xyz.kd5ujc.scarab.crypto.pq.jvm.SumKes.Form

/** Development tool: indicative timings of the Sum6KES over an ML-DSA-44 leaf (CIP-0213) on the JVM
  * ([[MlDsa44Kes]], [[SumKes]]), in both forms: the whole key's generation from a seed, a signature
  * at period 0 and at period 37 (the leaf key made again from its seed each time), a verification,
  * the evolutions 0 -> 1 and 31 -> 32 (the one that makes the right half's 32 leaves), and the
  * leaf's own key generation and signature. The leaf seed is ML-DSA's seed itself and signing is
  * hedged with a `SecureRandom`; a 1 KiB message. Each signature made is checked to verify.
  *
  * Per operation: a warm-up of `--warmup=<seconds>` (default 5), then `--rounds=<n>` (default 25)
  * timed batches of about 50 ms each. It prints one `TIMING` line per operation with the median,
  * the 10th and 90th percentiles and the least of the per-call times in microseconds. Times on a
  * shared machine are indicative only.
  *
  * `tools/runMain xyz.kd5ujc.scarab.crypto.pq.jvm.KesLeafTiming [--warmup=<s>] [--rounds=<n>]`
  */
object KesLeafTiming extends IOApp:
  private final case class Operation(name: String, run: () => Either[PqShim.Failure, Unit])

  private def get[A](what: String, e: Either[PqShim.Failure, A]): IO[A] =
    e.fold(f => IO.raiseError(new IllegalStateException(s"$what: $f")), IO.pure)

  private val message = Bytes.wrap(Array.tabulate[Byte](1024)(i => (i * 7).toByte))
  private val seed = Bytes.wrap(Array.tabulate[Byte](32)(i => (i * 5 + 1).toByte))

  private def at(key: SigningKey, period: Int): IO[SigningKey] =
    if key.period >= period then IO.pure(key)
    else
      get("evolve", key.evolve).flatMap(
        _.fold(IO.raiseError(new IllegalStateException(s"no period $period")))(at(_, period))
      )

  private def operations(leaf: Leaf, form: Form): IO[Vector[Operation]] =
    for
      key <- get("generate", MlDsa44Kes.generate(form, leaf, seed))
      key1 <- at(key, 1)
      key31 <- at(key1, 31)
      key37 <- at(key31, 37)
      signature <- get("sign", key37.sign(message))
      verified = SumKes.verify(key.construction, key.root, 37L, message, signature)
      _ <- IO.raiseUnless(verified == Right(true))(
        new IllegalStateException(s"$form: the signature at 37 does not verify: $verified")
      )
      name = (s: String) => s"$form $s"
    yield Vector(
      Operation(name("key generation"), () => MlDsa44Kes.generate(form, leaf, seed).void),
      Operation(name("sign at 0"), () => key.sign(message).void),
      Operation(name("sign at 37"), () => key37.sign(message).void),
      Operation(
        name("verify"),
        () =>
          SumKes
            .verify(key.construction, key.root, 37L, message, signature)
            .flatMap(ok => Either.cond(ok, (), PqShim.Failure.Malformed))
      ),
      Operation(name("evolve 0 -> 1"), () => key.evolve.void),
      Operation(name("evolve 31 -> 32"), () => key31.evolve.void)
    )

  private def leafOperations(leaf: Leaf): Vector[Operation] = Vector(
    Operation("ML-DSA-44 leaf key from seed", () => leaf.publicKey(seed).void),
    Operation("ML-DSA-44 leaf sign from seed", () => leaf.sign(seed, message).void)
  )

  /** The time of `calls` calls, each checked to succeed. */
  private def batch(o: Operation, calls: Int): IO[FiniteDuration] =
    Clock[IO]
      .timed(IO((0 until calls).count(_ => o.run().isRight)))
      .flatMap((time, done) =>
        IO.raiseWhen(done != calls)(new IllegalStateException(s"${o.name}: $done of $calls"))
          .as(time)
      )

  private def percentile(sorted: Vector[Double], p: Double): Double =
    sorted
      .lift(math.min(sorted.size - 1, (p * (sorted.size - 1)).round.toInt))
      .getOrElse(Double.NaN)

  private def measure(o: Operation, warmup: FiniteDuration, rounds: Int): IO[Unit] =
    for
      _ <- batch(o, 1).foreverM.timeoutTo(warmup, IO.unit)
      one <- batch(o, 1)
      calls = math.max(1, (50.millis.toNanos / math.max(1L, one.toNanos)).toInt)
      times <- (0 until rounds).toVector.traverse(_ => batch(o, calls))
      s = times.map(_.toNanos.toDouble / calls / 1000).sorted
      _ <- IO.println(
        f"TIMING ${o.name}%-38s median ${percentile(s, 0.5)}%10.1f p10 ${percentile(s, 0.1)}%10.1f " +
          f"p90 ${percentile(s, 0.9)}%10.1f min ${s.headOption.getOrElse(Double.NaN)}%10.1f us, " +
          s"${s.size} batches of $calls"
      )
    yield ()

  private def flag(args: List[String], name: String): Option[Int] =
    args
      .collectFirst { case a if a.startsWith(s"--$name=") => a.drop(name.length + 3) }
      .flatMap(_.toIntOption)

  def run(args: List[String]): IO[ExitCode] =
    val warmup = flag(args, "warmup").getOrElse(5).seconds
    val rounds = flag(args, "rounds").getOrElse(25)
    val leaf = Leaf(Derivation.Direct, Randomness.Hedged(new SecureRandom()))
    for
      _ <- IO.println(
        s"HOST processors=${Runtime.getRuntime.availableProcessors()} " +
          s"java=${System.getProperty("java.version")} warmup=$warmup rounds=$rounds"
      )
      plain <- operations(leaf, Form.Plain)
      hashed <- operations(leaf, Form.HashedCompact)
      _ <- (leafOperations(leaf) ++ plain ++ hashed).traverse_(measure(_, warmup, rounds))
    yield ExitCode.Success
