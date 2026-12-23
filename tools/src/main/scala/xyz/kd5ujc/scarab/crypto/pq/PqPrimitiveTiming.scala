// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import java.lang.management.ManagementFactory
import java.nio.file.Path
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes

/** Development tool: the time of the post-quantum primitives a node of Dingo's prototype network
  * uses, as Scarab calls them: on the JVM, through the library of `native/pqshim`.
  *
  * `tools/runMain xyz.kd5ujc.scarab.crypto.pq.PqPrimitiveTiming [rounds [library]]`
  *
  * Timed: ML-DSA-44 verification; FN-DSA-512 verification and signing from a seed; the LaV VRF's
  * proof and its verification; and for both KES schemes key generation, signing, verification and
  * one evolution, from period 0 and from the period whose step is the slowest of the 63, which the
  * tool finds by timing every step. Messages are 32 bytes.
  *
  * Each operation is first called until it has run for [[Settle]], then timed in `rounds` samples
  * (default 15) of as many calls as take about [[Sample]] (one call for the slow ones). A row gives
  * the median, the mean, the tenth and ninetieth percentile, the least and the greatest time of a
  * call over the samples, on the monotonic clock around the calls; and the mean time the library
  * itself measured for the same calls (`scarab_pq_stats`), so the difference is the JVM's side of a
  * call: the downcall and the copying of the arguments and the result. The LaV proof's time varies
  * from call to call by an order of magnitude: read its mean and its spread, not its median alone.
  *
  * The numbers describe the host they were measured on, at its load: the tool prints both.
  */
object PqPrimitiveTiming extends IOApp:
  private val Settle = 300.millis
  private val Sample = 20.millis
  private val MostCalls = 5000

  private def seed(b: Int): Bytes = Bytes(Vector.fill(32)(b.toByte))
  private val message = seed(0x5a)

  private def failed[A](what: String, why: Any): IO[A] =
    IO.raiseError(new IllegalStateException(s"$what: $why"))

  private def got[E, A](what: String)(result: Either[E, A]): IO[A] =
    result.fold(failed(what, _), IO.pure)

  private final case class Row(
      name: String,
      calls: Int,
      perCall: Vector[Double],
      inside: Double
  ):
    private val sorted = perCall.sorted
    private def at(q: Double): Double = sorted(((sorted.size - 1) * q).round.toInt)
    def median: Double = at(0.5)
    def mean: Double = perCall.sum / perCall.size
    def cells: Vector[String] =
      Vector(name, calls.toString) ++
        Vector(median, mean, at(0.1), at(0.9), sorted.head, sorted.last, inside).map(shown) :+
        f"${(mean - inside) / mean * 100}%.1f %%"

  private def shown(nanos: Double): String =
    if nanos >= 1e6 then f"${nanos / 1e6}%.2f ms" else f"${nanos / 1e3}%.1f us"

  /** `calls` calls of `op`, in nanoseconds; a call that fails ends the run. */
  private def timed(what: String, calls: Int)(op: () => Boolean): IO[Double] =
    IO.monotonic.flatMap { began =>
      IO.blocking((0 until calls).forall(_ => op())).flatMap { held =>
        IO.monotonic.map(ended => (ended - began).toNanos.toDouble).flatTap { _ =>
          failed[Unit](what, "a call failed").unlessA(held)
        }
      }
    }

  private def settled(what: String, op: () => Boolean, spent: Double, calls: Int): IO[Double] =
    if spent >= Settle.toNanos then IO.pure(spent / calls)
    else timed(what, 1)(op).flatMap(took => settled(what, op, spent + took, calls + 1))

  private def totals(shim: PqShim): IO[(Long, Long)] =
    shim.stats[IO].flatMap(got("the library's statistics")).map { stats =>
      (stats.map(_.calls).sum, stats.map(_.nanos).sum)
    }

  /** One row: `op` makes exactly one call of the library. */
  private def row(shim: PqShim, rounds: Int)(name: String)(op: () => Boolean): IO[Row] =
    for
      one <- settled(name, op, 0.0, 0)
      calls = (Sample.toNanos / one).toInt.max(1).min(MostCalls)
      before <- totals(shim)
      samples <- timed(name, calls)(op).replicateA(rounds)
      after <- totals(shim)
      made = after._1 - before._1
      _ <- failed[Unit](name, s"$made calls of the library for ${rounds.toLong * calls}")
        .unlessA(made == rounds.toLong * calls)
    yield Row(name, calls, samples.toVector.map(_ / calls), (after._2 - before._2).toDouble / made)

  private def table(header: Vector[String], rows: Vector[Vector[String]]): String =
    (header +: header.map(_ => "---") +: rows).map(_.mkString("| ", " | ", " |")).mkString("\n")

  /** The median time of each of the 63 evolutions of a key of `scheme`, over `rounds` keys. */
  private def evolutions(
      network: PqShim.Network,
      scheme: PqKesScheme,
      rounds: Int
  ): IO[Vector[Double]] =
    val steps = (0 until PqKesKey.Periods - 1).toVector
    got(s"$scheme key")(PqKesKey.generated(network, scheme, seed(0x11))).flatMap { base =>
      IO(base.copy)
        .flatMap(key =>
          steps.traverse(p => timed(s"$scheme evolution $p", 1)(() => key.evolveTo(p + 1).isRight))
        )
        .replicateA(rounds)
        .map(runs => steps.map(p => runs.map(_(p)).sorted.apply(rounds / 2)))
    }

  private def kes(network: PqShim.Network, scheme: PqKesScheme, rounds: Int): IO[Vector[Row]] =
    val measured = row(network.shim, rounds)
    val name = scheme match
      case PqKesScheme.Sum6FnDsa512              => "Sum6KES FN-DSA-512"
      case PqKesScheme.HashedCompactSum6FnDsa512 => "hashed compact Sum6KES FN-DSA-512"
      case PqKesScheme.Sum6MlDsa44               => "Sum6KES ML-DSA-44"
      case PqKesScheme.HashedCompactSum6MlDsa44  => "hashed compact Sum6KES ML-DSA-44"
    for
      profile <- evolutions(network, scheme, rounds.min(5))
      worst = profile.indexOf(profile.max)
      _ <- IO.println(
        s"\n$name, median time of each evolution in ms, from period 0 on: " +
          profile.map(t => f"${t / 1e6}%.1f").mkString(" ")
      )
      key <- got(s"$name key")(PqKesKey.generated(network, scheme, seed(0x11)))
      late <- IO(key.copy).flatTap(k => got(s"$name evolution")(k.evolveTo(worst)))
      signature <- got(s"$name signature")(key.sign(message))
      _ <- IO.println(
        s"$name: signing key ${PqKesKey.keyBytes(scheme)} bytes, verification key " +
          s"${key.verificationKey.size} bytes, signature object ${signature.size} bytes"
      )
      rows <- Vector(
        measured(s"$name key generation")(() =>
          network.shim.kesKeyGenerate(scheme, seed(0x11)).isRight
        ),
        measured(s"$name sign")(() => key.sign(message).isRight),
        measured(s"$name verify")(() =>
          network.kesVerifyObject(key.verificationKey, 0L, message, signature).contains(true)
        ),
        measured(s"$name evolve 0 -> 1")(() => key.copy.evolveTo(1).isRight),
        measured(s"$name evolve $worst -> ${worst + 1} (slowest)")(() =>
          late.copy.evolveTo(worst + 1).isRight
        )
      ).sequence
    yield rows

  private def signatures(shim: PqShim, rounds: Int): IO[Vector[Row]] =
    def scheme(name: String, algorithm: PqAlgorithm, signing: Boolean): IO[Vector[Row]] =
      for
        key <- got(s"$name key")(shim.publicKeyObject(algorithm, seed(0x07)))
        signature <- got(s"$name signature")(shim.signObject(algorithm, seed(0x07), message))
        _ <- IO.println(
          s"$name: key object ${key.size} bytes, signature object ${signature.size} bytes"
        )
        verify <- row(shim, rounds)(s"$name verify")(() =>
          shim.verifyObject(key, message, signature).contains(true)
        )
        signed <-
          if signing then
            row(shim, rounds)(s"$name sign from seed")(() =>
              shim.signObject(algorithm, seed(0x07), message).isRight
            ).map(Vector(_))
          else IO.pure(Vector.empty[Row])
      yield verify +: signed
    (
      scheme("ML-DSA-44", PqAlgorithm.MlDsa44, signing = false),
      scheme("FN-DSA-512", PqAlgorithm.FnDsa512, signing = true)
    ).mapN(_ ++ _)

  private def vrf(network: PqShim.Network, rounds: Int): IO[Vector[Row]] =
    for
      key <- got("LaV key")(PqVrfKey.fromSeed(network, seed(0x07).toArray))
      proved <- got("LaV proof")(key.prove(message))
      _ <- IO.println(
        s"LaV VRF: key object ${key.publicKey.size} bytes, proof object ${proved.proof.size} " +
          s"bytes, output ${proved.output.size} bytes"
      )
      prove <- row(network.shim, rounds)("LaV VRF prove")(() => key.prove(message).isRight)
      verify <- row(network.shim, rounds)("LaV VRF verify")(() =>
        network.vrfVerify(key.publicKey, message, proved.output, proved.proof).contains(true)
      )
    yield Vector(prove, verify)

  private def host: IO[String] = IO {
    val os = ManagementFactory.getOperatingSystemMXBean
    s"${os.getAvailableProcessors} processors, ${os.getArch}, load average of the last minute " +
      f"${os.getSystemLoadAverage}%.2f, ${sys.props("java.vm.name")} ${sys.props("java.version")}"
  }

  def run(args: List[String]): IO[ExitCode] =
    val rounds = args.headOption.flatMap(_.toIntOption).filter(_ > 0).getOrElse(15)
    val library = args.lift(1).orElse(sys.env.get("SCARAB_PQSHIM"))
    val path = Path.of(library.getOrElse("native/pqshim/target/libpqshim.so"))
    val setup = VrfParamsSeed.fromBytes(seed(0x42))
    PqShim
      .loadEither[IO](path)
      .flatMap(_.fold(why => failed("the library", why.message), IO.pure))
      .flatMap { shim =>
        setup.fold(failed[ExitCode]("the VRF setup", "no seed")) { parameters =>
          shim.network[IO](parameters).use { made =>
            for
              network <- got("the VRF setup")(made)
              before <- host
              _ <- IO.println(s"host before: $before\nrounds: $rounds\n")
              signed <- signatures(shim, rounds)
              proved <- vrf(network, rounds)
              plain <- kes(network, PqKesScheme.Sum6FnDsa512, rounds)
              compact <- kes(network, PqKesScheme.HashedCompactSum6FnDsa512, rounds)
              after <- host
              _ <- IO.println(
                "\n" + table(
                  Vector(
                    "operation",
                    "calls per sample",
                    "median",
                    "mean",
                    "p10",
                    "p90",
                    "least",
                    "greatest",
                    "inside the library (mean)",
                    "JVM side of the mean"
                  ),
                  (signed ++ proved ++ plain ++ compact).map(_.cells)
                )
              )
              _ <- IO.println(s"\nhost after: $after")
            yield ExitCode.Success
          }
        }
      }
