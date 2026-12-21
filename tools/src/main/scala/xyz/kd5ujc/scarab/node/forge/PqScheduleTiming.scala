// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.data.NonEmptyList
import cats.effect.{ExitCode, IO, IOApp}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqCrypto, PqShim}
import xyz.kd5ujc.scarab.crypto.pq.jvm.JvmVerifier
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, VrfSigningKey}
import xyz.kd5ujc.scarab.ledger.{ForgeError, GenesisPqCrypto, Nonce}

/** Measurement tool: how long a pool of a post-quantum network takes to decide an epoch's leader
  * schedule by Scarab's forger check ([[Leadership.check]] of each slot), with its VRF key read as
  * a node with `--pq-crypto jvm` reads it and as one with `--pq-crypto shim` does. The JVM's key
  * (`crypto.pq.jvm.JvmVrfKey`) computes the output alone for a slot it does not lead and proves
  * only a slot it leads; the library's proves every slot, as it has no output without its proof.
  * For a pool of little stake nearly every slot is output-only, so the difference between the two
  * times is what computing the output without its proof saves.
  *
  * `tools/runMain xyz.kd5ujc.scarab.node.forge.PqScheduleTiming SHELLEY_GENESIS VRF_SKEY EPOCH NONCE POOL_STAKE TOTAL_STAKE PROVERS THREADS [SLOTS]`
  *
  *   - The first six as [[PqLeaderSlots]] takes them: the network's Shelley genesis file, the
  *     pool's VRF signing key file (read as the node reads it, its permissions checked; nothing of
  *     it is printed), and the epoch with its nonce and stakes as Dingo's `leader schedule
  *     calculated` line gives them. The epoch starts at `EPOCH` times the genesis's epoch length.
  *   - `PROVERS`: `jvm`, `shim`, or both separated by a comma, run one after the other over the
  *     same slots with the same key file, in the order given.
  *   - `THREADS`: how many batches of 200 slots are decided at once, each on a thread of its own.
  *   - `SLOTS`: only the epoch's first `SLOTS` slots (default: the whole epoch).
  *
  * Per prover it prints a `TIMING` line (slots, slots led, seconds, slots a second, a thread's
  * slots a second, and the seconds 17 threads would take for the whole epoch at a thread's rate: a
  * projection linear in threads, which holds no further than the processors that run them, and in
  * slots, which holds where few are led), a `CALLS` line (the VRF calls its key made during the
  * walk, as the JVM's or the library's counters have them) and its slots in the form of Dingo's
  * `leader_slot_list`. With both provers a `SCHEDULES` line says whether the two lists are the
  * same, and the exit status is 1 if they are not. The time is the walk over the slots alone, the
  * JIT's warm-up included; the key is read before it. The library is the one `SCARAB_PQSHIM` names,
  * or `native/pqshim/target/libpqshim.so`. Not for production use.
  */
object PqScheduleTiming extends IOApp:
  private val Batch = 200
  private val Projected = 17

  private def failed[A](what: String, why: Any): IO[A] =
    IO.raiseError(new IllegalArgumentException(s"$what: $why"))

  private def got[E, A](what: String)(result: Either[E, A]): IO[A] =
    result.fold(failed(what, _), IO.pure)

  private def wanted[A](what: String)(result: Option[A]): IO[A] =
    result.fold(failed[A](what, "missing or malformed"))(IO.pure)

  /** Whose VRF key decides the slots, by the name of its `--pq-crypto` choice. */
  private enum Prover(val flag: String):
    case Jvm extends Prover("jvm")
    case Shim extends Prover("shim")

  private object Prover:
    def parsed(text: String): Option[NonEmptyList[Prover]] =
      text
        .split(',')
        .toList
        .traverse(name => Prover.values.find(_.flag == name))
        .flatMap(NonEmptyList.fromList)

  private final case class Network(epochLength: BigInt, f: Leader.Fraction, pq: PqCrypto.Enabled)

  private def network(file: Path): IO[Network] =
    for
      text <- IO.blocking(Files.readString(file))
      json <- got("the genesis")(parse(text))
      length <- wanted("epochLength")(json.hcursor.get[BigInt]("epochLength").toOption)
      coeff <- wanted("activeSlotsCoeff")(json.hcursor.get[BigDecimal]("activeSlotsCoeff").toOption)
      denominator = BigInt(10).pow(coeff.scale.max(0))
      numerator = (coeff * BigDecimal(denominator)).toBigInt
      common = numerator.gcd(denominator)
      f <- got("activeSlotsCoeff")(
        Leader.Fraction.checked(numerator / common, denominator / common)
      )
      pq <- got("pqCrypto")(GenesisPqCrypto.read(json: Json)).flatMap {
        case on: PqCrypto.Enabled => IO.pure(on)
        case PqCrypto.Disabled => failed[PqCrypto.Enabled]("pqCrypto", "not enabled in the genesis")
      }
    yield Network(length, f, pq)

  /** The epoch's inputs, as Dingo's schedule line gives them. */
  private final case class Epoch(slots: Vector[BigInt], nonce: Nonce, stake: BigInt, total: BigInt)

  /** One prover's walk over the slots: the slots led, the time, and the VRF calls made. */
  private final case class Walk(
      prover: Prover,
      led: Vector[BigInt],
      took: FiniteDuration,
      calls: Vector[(String, Long)]
  )

  /** The slots of `slots` the key leads; a check that fails otherwise ends the run. */
  private def led(
      slots: Vector[BigInt],
      epoch: Epoch,
      key: VrfSigningKey,
      f: Leader.Fraction
  ): IO[Vector[BigInt]] =
    IO.blocking(
      slots.traverse(slot =>
        Leadership.check(slot, epoch.nonce, key, epoch.stake, epoch.total, f) match
          case Right(_)                      => Right(Some(slot))
          case Left(ForgeError.NotLeader(_)) => Right(None)
          case Left(other)                   => Left(slot -> other)
      )
    ).flatMap(got("a slot's check")(_))
      .map(_.flatten)

  /** The key `prover` reads from `skey`, and a reading of the counters its VRF calls move. */
  private def keyOf(
      prover: Prover,
      library: PqShim.Network,
      net: Network,
      skey: Path
  ): IO[(VrfSigningKey, IO[Vector[(String, Long)]])] =
    prover match
      case Prover.Shim =>
        got("the VRF key")(new PoolKeys.PostQuantum(library, net.pq).vrfSigningKey(skey)).map(key =>
          key -> library.shim
            .stats[IO]
            .flatMap(got("the library's counters")(_))
            .map(_.map(s => s.operation.toString -> s.calls))
        )
      case Prover.Jvm =>
        for
          verifier <- IO(JvmVerifier(net.pq.vrfParamsSeed))
          key <- got("the JVM's VRF key")(
            new PoolKeys.PostQuantum(library, net.pq, PoolKeys.VrfProver.Jvm(verifier))
              .vrfSigningKey(skey)
          )
        yield key -> verifier.calls.stats[IO].map(_.map((op, n) => op.toString -> n))

  private def walk(
      prover: Prover,
      library: PqShim.Network,
      net: Network,
      skey: Path,
      epoch: Epoch,
      threads: Int
  ): IO[Walk] =
    for
      (key, counters) <- keyOf(prover, library, net, skey)
      before <- counters
      timed <- epoch.slots
        .grouped(Batch)
        .toVector
        .parTraverseN(threads)(batch => led(batch, epoch, key, net.f))
        .timed
      after <- counters
      (took, found) = timed
      earlier = before.toMap
      moved = after.map((op, n) => op -> (n - earlier.getOrElse(op, 0L))).filter(_._2 != 0L)
    yield Walk(prover, found.flatten.sorted, took, moved)

  private def report(walk: Walk, slots: Int, epochLength: BigInt, threads: Int): IO[Unit] =
    val seconds = walk.took.toNanos.toDouble / 1e9
    val rate = slots / seconds
    val perThread = rate / threads
    IO.println(
      f"TIMING prover=${walk.prover.flag} threads=$threads slots=$slots led=${walk.led.size} " +
        f"seconds=$seconds%.1f slots-per-second=$rate%.1f per-thread=$perThread%.2f " +
        f"projected-epoch-$Projected-threads-seconds=${epochLength.toDouble / (perThread * Projected)}%.0f"
    ) *>
      IO.println(
        s"CALLS prover=${walk.prover.flag} " +
          walk.calls.map((op, n) => s"$op=$n").mkString(" ")
      ) *>
      IO.println(
        s"leader_slot_list prover=${walk.prover.flag}: ${walk.led.mkString("[", ",", "]")}"
      )

  def run(args: List[String]): IO[ExitCode] =
    args match
      case genesis :: skey :: epochText :: nonceText :: stakeText :: totalText :: proversText ::
          threadsText :: rest =>
        for
          net <- network(Path.of(genesis))
          epochNumber <- wanted("EPOCH")(epochText.toIntOption.map(BigInt(_)))
          nonce <- wanted("NONCE")(Bytes.fromHex(nonceText).toOption.filter(_.size == 32))
          stake <- wanted("POOL_STAKE")(Either.catchNonFatal(BigInt(stakeText)).toOption)
          total <- wanted("TOTAL_STAKE")(Either.catchNonFatal(BigInt(totalText)).toOption)
          provers <- wanted("PROVERS")(Prover.parsed(proversText))
          threads <- wanted("THREADS")(threadsText.toIntOption.filter(_ > 0))
          count <- rest.headOption.fold(IO.pure(net.epochLength))(text =>
            wanted("SLOTS")(text.toIntOption.filter(_ > 0).map(BigInt(_)))
          )
          first = epochNumber * net.epochLength
          slots = (first until first + count.min(net.epochLength)).toVector
          epoch = Epoch(slots, Nonce.Hash(nonce), stake, total)
          processors <- IO(Runtime.getRuntime.availableProcessors)
          _ <- IO.println(
            s"HOST processors=$processors java=${Runtime.version} epoch=$epochNumber slots " +
              s"${slots.headOption.getOrElse(first)} to ${slots.lastOption.getOrElse(first)} " +
              s"stake $stake of $total, provers ${provers.map(_.flag).toList.mkString(",")}, " +
              s"$threads threads"
          )
          path <- IO(sys.env.getOrElse("SCARAB_PQSHIM", "native/pqshim/target/libpqshim.so"))
          shim <- PqShim
            .loadEither[IO](Path.of(path))
            .flatMap(_.fold(why => failed[PqShim]("the library", why.message), IO.pure))
          walks <- shim.network[IO](net.pq.vrfParamsSeed).use { made =>
            got("the VRF setup")(made).flatMap(library =>
              provers.traverse(prover =>
                walk(prover, library, net, Path.of(skey), epoch, threads)
                  .flatTap(report(_, slots.size, net.epochLength, threads))
              )
            )
          }
          same = walks.forall(_.led == walks.head.led)
          _ <- IO
            .println(s"SCHEDULES same=$same ${walks.map(_.prover.flag).toList.mkString(",")}")
            .whenA(walks.size > 1)
        yield if same then ExitCode.Success else ExitCode.Error
      case _ =>
        IO.println(
          "usage: PqScheduleTiming SHELLEY_GENESIS VRF_SKEY EPOCH NONCE POOL_STAKE TOTAL_STAKE " +
            "PROVERS(jvm|shim|jvm,shim) THREADS [SLOTS]"
        ).as(ExitCode(2))
