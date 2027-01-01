// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import cats.effect.{Clock, ExitCode, IO, IOApp}
import cats.syntax.all.*
import io.circe.Json
import io.circe.syntax.*
import java.nio.file.Path
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes

/** BLS12-381 libraries behind `scripts/bench/bls/scarab_bls.h` in this JVM (#2056, stage 2).
  *
  *   - `replay <lib.so>...`: the corpus of the reference's answers through each library; the exit
  *     code is 1 if any answers a case unlike the reference.
  *   - `bench <seconds> <lib.so>...`: the time of each builtin's operation, as [[Bls12_381]] does
  *     it today ("scarab") and through each library, in turn; a line of JSON each.
  */
object CandidateBlsMain extends IOApp:
  override protected def runtimeConfig =
    super.runtimeConfig.copy(cpuStarvationCheckInitialDelay = Duration.Inf)

  def run(args: List[String]): IO[ExitCode] = args match
    case "replay" :: (first :: rest) => (first :: rest).traverse(replayed).map(worst)
    case "bench" :: seconds :: libraries =>
      for
        share <- IO(seconds.toInt.seconds)
        backends <- libraries.traverse(loaded(_, guarded = false))
        _ <- bench(share, ScarabBls :: backends)
      yield ExitCode.Success
    case _ => IO.println("replay <lib.so>... | bench <seconds> <lib.so>...").as(ExitCode(2))

  private def worst(codes: List[ExitCode]): ExitCode = ExitCode(codes.map(_.code).max)
  private def loaded(library: String, guarded: Boolean): IO[BlsBackend] =
    IO.blocking(new CandidateBls(Path.of(library).toAbsolutePath, guarded))

  private def replayed(library: String): IO[ExitCode] =
    for
      backend <- loaded(library, guarded = true)
      cases <- IO.blocking(BlsReplay.answered())
      differences <- IO.blocking(BlsReplay.differences(backend, cases))
      _ <- IO.println(s"${backend.name}: ${cases.size} cases, ${differences.size} differences")
      _ <- differences.take(40).traverse_(d => IO.println(d.take(600)))
    yield if differences.isEmpty then ExitCode.Success else ExitCode.Error

  /** An operation on prepared operands; the result is returned so that it is not optimised away. */
  private final case class Operation(name: String, run: Int => Any)

  private val Pool = 16
  private def text(s: String): Bytes = Bytes.wrap(s.getBytes("US-ASCII"))

  private def right[A](result: Either[BlsRefusal | BlsFault, A]): A =
    result.fold(e => throw new IllegalStateException(e.toString), identity)

  private def operations(b: BlsBackend): Vector[Operation] =
    val scalars = Vector.iterate(BigInt(3).modPow(200, BlsCurve.R), 780)(_ * 3 % BlsCurve.R)
    val tag = text("SCARAB-BLS-BENCH")
    def of[P](group: BlsGroup[P], g: String, long: Int): (Vector[P], Vector[Operation]) =
      // sums of two hashes: some libraries hash to a point with Z = 1, for which much is cheaper
      val points = Vector.tabulate(long)(i =>
        right(
          (
            group.hashToGroup(text(s"point $i"), tag),
            group.hashToGroup(text(s"other $i"), tag)
          ).flatMapN(group.add)
        )
      )
      val encodings = points.take(Pool).map(p => right(group.compress(p)))
      def at(i: Int): P = points(i % Pool)
      def sum(n: Int): Operation =
        val (ks, ps) = (scalars.take(n), points.take(n))
        Operation(s"${g}_msm_$n", _ => right(group.multiScalarMul(ks, ps)))
      points -> Vector(
        Operation(s"${g}_add", i => right(group.add(at(i), at(i + 5)))),
        Operation(s"${g}_neg", i => right(group.neg(at(i)))),
        Operation(s"${g}_equal", i => right(group.equal(at(i), at(i)))),
        // a sum first: an element keeps the encoding it was asked for once
        Operation(
          s"${g}_add_compress",
          i => right(group.add(at(i), at(i + 5)).flatMap(group.compress))
        ),
        Operation(s"${g}_uncompress", i => right(group.uncompress(encodings(i % Pool)))),
        Operation(s"${g}_mul", i => right(group.scalarMul(scalars(i % Pool), at(i), false))),
        Operation(s"${g}_hash", _ => right(group.hashToGroup(text("a message"), tag))),
        sum(10),
        sum(100),
        sum(long)
      )
    val (ones, first) = of(b.g1, "g1", 780)
    val (twos, second) = of(b.g2, "g2", 280)
    // one pairing by two Miller results, as a script's check has them: e(k P, Q) = e(P, k Q)
    val k = BigInt(3).modPow(300, BlsCurve.R)
    val loops = Vector.tabulate(Pool)(i =>
      right(b.g1.scalarMul(k, ones(i), false).flatMap(b.millerLoop(_, twos(i))))
    )
    val same = Vector.tabulate(Pool)(i =>
      right(b.g2.scalarMul(k, twos(i), false).flatMap(b.millerLoop(ones(i), _)))
    )
    first ++ second ++ Vector(
      Operation("miller", i => right(b.millerLoop(ones(i % Pool), twos(i % Pool)))),
      Operation("ml_mul", i => right(b.mulMlResult(loops(i % Pool), loops((i + 5) % Pool)))),
      Operation("final_verify", i => right(b.finalVerify(loops(i % Pool), same(i % Pool))))
    )

  /** Nanoseconds for each of `times` runs. */
  private def timed(operation: Operation, times: Int): IO[Double] =
    Clock[IO]
      .timed(
        IO((0 until times).foldLeft(0)((h, i) => h ^ System.identityHashCode(operation.run(i))))
      )
      .map((took, _) => took.toNanos.toDouble / times)

  private def bench(total: FiniteDuration, backends: List[BlsBackend]): IO[Unit] =
    val Samples = 21
    val all = backends.map(b => b.name -> operations(b))
    val count = all.headOption.fold(0)(_._2.size)
    val share = total.toNanos.toDouble / count / backends.size / (Samples + 4)
    (0 until count).toList.traverse_ { o =>
      for
        sized <- all.traverse { (name, ops) =>
          val operation = ops(o)
          for
            one <- timed(operation, 2)
            warm = (share * 2 / one).toInt.max(2)
            _ <- timed(operation, warm)
            again <- timed(operation, warm)
          yield (name, operation, (share / again).toInt.max(1))
        }
        samples <- (0 until Samples).toList.traverse(_ =>
          sized.traverse((_, operation, times) => timed(operation, times))
        )
        _ <- sized.zip(samples.transpose).traverse_ { case ((name, operation, times), ns) =>
          val sorted = ns.sorted.toVector
          IO.println(
            Json
              .obj(
                "op" := operation.name,
                "lib" := name,
                "ns" := sorted(Samples / 2),
                "p10" := sorted(Samples / 10),
                "p90" := sorted(Samples * 9 / 10),
                "reps" := times
              )
              .noSpaces
          )
        }
      yield ()
    }
