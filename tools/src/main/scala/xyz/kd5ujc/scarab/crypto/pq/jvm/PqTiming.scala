// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.{Clock, ExitCode, IO, IOApp}
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqAlgorithm,
  PqKesScheme,
  PqShim,
  PqShimLibrary,
  PqVerifier,
  VrfParamsSeed
}

/** Development tool: indicative timings of each post-quantum verification, the JVM's
  * ([[JvmVerifier]]) against the library's (`native/pqshim`, through `PqShim.Network`), on inputs
  * the library makes: a signature object of each signature scheme over a 1 KiB message, a KES
  * signature of each form at period 37, and a LaV certificate of a 32-byte VRF input. Each answer
  * is checked to be `Right(true)` while it is timed.
  *
  * Per verification and implementation: a warm-up of `--warmup=<seconds>` (default 10), then
  * `--rounds=<n>` (default 30) timed batches of about 50 ms each, the two implementations
  * alternating batch by batch, so that a change of load falls on both. It prints one `TIMING` line
  * per verification and implementation with the median, the 10th and 90th percentiles and the least
  * of the per-call times in microseconds, and the batch size; and the one-off cost of the JVM's
  * expansion of the LaV setup. Times on a shared machine are indicative only.
  *
  * `--only=<name>` times only the verification of that name (`LaV128Fs`, `FnDsa512`, ...).
  *
  * `tools/runMain xyz.kd5ujc.scarab.crypto.pq.jvm.PqTiming [--warmup=<s>] [--rounds=<n>] [--only=<name>]`
  */
object PqTiming extends IOApp:
  private type Verdict = Either[PqShim.Failure, Boolean]

  /** A verification, as each implementation is asked it. */
  private final case class Case(name: String, ask: PqVerifier => Verdict)

  private def get[A](what: String, e: Either[PqShim.Failure, A]): IO[A] =
    e.fold(f => IO.raiseError(new IllegalStateException(s"$what: $f")), IO.pure)

  private val message = Bytes.wrap(Array.tabulate[Byte](1024)(i => (i * 7).toByte))
  private val vrfInput = Bytes.wrap(Array.tabulate[Byte](32)(i => (i * 3).toByte))

  private def cases(library: PqShim.Network): IO[Vector[Case]] =
    val seed32 = Bytes.wrap(Array.fill[Byte](32)(5))
    val signatures = Vector(
      PqAlgorithm.MlDsa44 -> seed32,
      PqAlgorithm.MlDsa65 -> seed32,
      PqAlgorithm.MlDsa87 -> seed32,
      PqAlgorithm.SlhDsaSha2128s -> Bytes.wrap(Array.fill[Byte](48)(5)),
      PqAlgorithm.FnDsa512 -> seed32
    ).traverse { (algorithm, seed) =>
      for
        key <- get(s"$algorithm key", library.shim.publicKeyObject(algorithm, seed))
        signature <- get(s"$algorithm sign", library.shim.signObject(algorithm, seed, message))
      yield Case(algorithm.toString, _.verifyObject(key, message, signature))
    }
    val kes = Vector(PqKesScheme.Sum6FnDsa512, PqKesScheme.HashedCompactSum6FnDsa512).traverse {
      scheme =>
        get(s"$scheme sign", library.shim.kesSignAt(scheme, seed32, 37L, message)).map {
          (root, signature) =>
            Case(scheme.toString, _.kesVerifyObject(root, 37L, message, signature))
        }
    }
    val vrf =
      for
        key <- get("LaV key", library.vrfPublicKeyObject(seed32.toArray))
        proved <- get("LaV prove", library.vrfProve(seed32.toArray, vrfInput))
      yield Case("LaV128Fs", _.vrfVerify(key, vrfInput, proved._1, proved._2))
    (signatures, kes, vrf).mapN((s, k, v) => s ++ k :+ v)

  /** The time of `calls` calls, each checked to be `Right(true)`. */
  private def batch(verifier: PqVerifier, c: Case, calls: Int): IO[FiniteDuration] =
    Clock[IO]
      .timed(IO((0 until calls).count(_ => c.ask(verifier) == Right(true))))
      .flatMap((time, accepted) =>
        IO.raiseWhen(accepted != calls)(
          new IllegalStateException(s"${c.name}: $accepted of $calls verified")
        ).as(time)
      )

  /** Calls in a batch of about 50 ms, from the time of one. */
  private def sized(verifier: PqVerifier, c: Case): IO[Int] =
    batch(verifier, c, 1).map(one =>
      math.max(1, (50.millis.toNanos / math.max(1L, one.toNanos)).toInt)
    )

  private def warm(verifier: PqVerifier, c: Case, budget: FiniteDuration): IO[Unit] =
    batch(verifier, c, 1).foreverM.timeoutTo(budget, IO.unit)

  private def percentile(sorted: Vector[Double], p: Double): Double =
    sorted
      .lift(math.min(sorted.size - 1, (p * (sorted.size - 1)).round.toInt))
      .getOrElse(Double.NaN)

  private def line(name: String, backend: String, perCall: Vector[Double], calls: Int): String =
    val s = perCall.sorted
    f"TIMING $name%-28s $backend%-7s median ${percentile(s, 0.5)}%10.1f p10 ${percentile(s, 0.1)}%10.1f " +
      f"p90 ${percentile(s, 0.9)}%10.1f min ${s.headOption.getOrElse(Double.NaN)}%10.1f us, ${s.size} batches of $calls"

  private def measure(
      jvm: PqVerifier,
      library: PqVerifier,
      c: Case,
      warmup: FiniteDuration,
      rounds: Int
  ) =
    for
      _ <- warm(jvm, c, warmup / 2) *> warm(library, c, warmup / 2)
      jvmCalls <- sized(jvm, c)
      libraryCalls <- sized(library, c)
      times <- (0 until rounds).toVector.traverse(_ =>
        (batch(jvm, c, jvmCalls), batch(library, c, libraryCalls)).tupled
      )
      us = (d: FiniteDuration, calls: Int) => d.toNanos.toDouble / calls / 1000
      _ <- IO.println(line(c.name, "jvm", times.map((j, _) => us(j, jvmCalls)), jvmCalls))
      _ <- IO.println(
        line(c.name, "library", times.map((_, l) => us(l, libraryCalls)), libraryCalls)
      )
    yield ()

  private def flag(args: List[String], name: String): Option[Int] =
    args
      .collectFirst { case a if a.startsWith(s"--$name=") => a.drop(name.length + 3) }
      .flatMap(_.toIntOption)

  def run(args: List[String]): IO[ExitCode] =
    val warmup = flag(args, "warmup").getOrElse(10).seconds
    val rounds = flag(args, "rounds").getOrElse(30)
    val only = args.collectFirst { case a if a.startsWith("--only=") => a.drop("--only=".length) }
    val setup = VrfParamsSeed.fromBytes(Bytes.wrap(Array.fill[Byte](32)(1)))
    (setup, Option.when(PqShimLibrary.present)(())).tupled.fold(
      IO.println(s"the library ${PqShimLibrary.path} is not built").as(ExitCode(2))
    ) { (s, _) =>
      PqShimLibrary.network(s).use {
        case Left(why) => IO.println(s"the library refused the setup: $why").as(ExitCode(2))
        case Right(library) =>
          for
            _ <- IO.println(
              s"HOST processors=${Runtime.getRuntime.availableProcessors()} " +
                s"java=${System.getProperty("java.version")} warmup=$warmup rounds=$rounds"
            )
            expansions <- (0 until 5).toVector.traverse(_ => Clock[IO].timed(IO(JvmVerifier(s))))
            _ <- IO.println(
              f"TIMING LaV setup expansion      jvm     " +
                expansions
                  .map(_._1.toMicros.toDouble)
                  .sorted
                  .map(t => f"$t%.0f")
                  .mkString(" ") + " us"
            )
            jvm = expansions.lastOption.fold(JvmVerifier(s))(_._2)
            all <- cases(library)
            _ <- all
              .filter(c => only.forall(_ == c.name))
              .traverse_(measure(jvm, library, _, warmup, rounds))
          yield ExitCode.Success
      }
    }
