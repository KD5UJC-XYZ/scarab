// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{ExitCode, IO, IOApp}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqCrypto, PqShim}
import xyz.kd5ujc.scarab.crypto.vrf.{PraosLeaderThreshold as Leader, VrfSigningKey}
import xyz.kd5ujc.scarab.ledger.{ForgeError, GenesisPqCrypto, Nonce}

/** Check tool: the slots of one epoch that a pool of a post-quantum network leads, as Scarab's
  * forger decides them ([[Leadership.check]] of each slot, the check of its leader schedule), to
  * compare with the list another node logs for the same epoch before Scarab forges with the key.
  *
  * `tools/runMain xyz.kd5ujc.scarab.node.forge.PqLeaderSlots SHELLEY_GENESIS VRF_SKEY EPOCH NONCE POOL_STAKE TOTAL_STAKE [THREADS [FIRST_SLOT]]`
  *
  *   - `SHELLEY_GENESIS`: the network's Shelley genesis file, for the epoch length, the active slot
  *     coefficient and the post-quantum setting (the VRF setup's seed).
  *   - `VRF_SKEY`: the pool's VRF signing key file, read as the node reads it, its permissions
  *     checked; nothing of it is printed but its verification key's size.
  *   - `EPOCH`, `NONCE` (64 hex digits), `POOL_STAKE`, `TOTAL_STAKE`: the epoch and its inputs, as
  *     Dingo's `leader schedule calculated` line gives them (`epoch`, `epoch_nonce`, `pool_stake`,
  *     `total_stake`).
  *   - `THREADS`: how many slots are decided at once (default: every processor but one).
  *   - `FIRST_SLOT`: the epoch's first slot, where it is not `EPOCH` times the epoch length.
  *
  * The library is the one `SCARAB_PQSHIM` names, or `native/pqshim/target/libpqshim.so`. A slot is
  * one LaV proof (about a tenth of a second): an epoch of 86,400 slots is hours of one processor.
  * The slots led are printed as they are found and, at the end, in the form of Dingo's
  * `leader_slot_list`.
  */
object PqLeaderSlots extends IOApp:
  private val Batch = 200

  private def failed[A](what: String, why: Any): IO[A] =
    IO.raiseError(new IllegalArgumentException(s"$what: $why"))

  private def got[E, A](what: String)(result: Either[E, A]): IO[A] =
    result.fold(failed(what, _), IO.pure)

  private def wanted[A](what: String)(result: Option[A]): IO[A] =
    result.fold(failed[A](what, "missing or malformed"))(IO.pure)

  private final case class Network(
      epochLength: BigInt,
      coefficient: String,
      f: Leader.Fraction,
      pq: PqCrypto.Enabled
  )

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
    yield Network(length, s"${numerator / common}/${denominator / common}", f, pq)

  /** The slots of `slots` the key leads; a check that fails otherwise ends the run. */
  private def led(
      slots: Vector[BigInt],
      nonce: Nonce,
      key: VrfSigningKey,
      stake: BigInt,
      total: BigInt,
      f: Leader.Fraction
  ): IO[Vector[BigInt]] =
    IO.blocking(
      slots.traverse(slot =>
        Leadership.check(slot, nonce, key, stake, total, f) match
          case Right(_)                      => Right(Some(slot))
          case Left(ForgeError.NotLeader(_)) => Right(None)
          case Left(other)                   => Left(slot -> other)
      )
    ).flatMap(got("a slot's check")(_))
      .map(_.flatten)

  def run(args: List[String]): IO[ExitCode] =
    args match
      case genesis :: skey :: epochText :: nonceText :: stakeText :: totalText :: rest =>
        for
          net <- network(Path.of(genesis))
          epoch <- wanted("EPOCH")(epochText.toIntOption.map(BigInt(_)))
          nonceBytes <- wanted("NONCE")(Bytes.fromHex(nonceText).toOption.filter(_.size == 32))
          stake <- wanted("POOL_STAKE")(Either.catchNonFatal(BigInt(stakeText)).toOption)
          total <- wanted("TOTAL_STAKE")(Either.catchNonFatal(BigInt(totalText)).toOption)
          processors <- IO(Runtime.getRuntime.availableProcessors)
          threads = rest.headOption
            .flatMap(_.toIntOption)
            .filter(_ > 0)
            .getOrElse((processors - 1).max(1))
          first = rest
            .lift(1)
            .flatMap(t => Either.catchNonFatal(BigInt(t)).toOption)
            .getOrElse(epoch * net.epochLength)
          library <- IO(sys.env.getOrElse("SCARAB_PQSHIM", "native/pqshim/target/libpqshim.so"))
          shim <- PqShim
            .loadEither[IO](Path.of(library))
            .flatMap(_.fold(why => failed[PqShim]("the library", why.message), IO.pure))
          slots <- shim.network[IO](net.pq.vrfParamsSeed).use { made =>
            for
              setup <- got("the VRF setup")(made)
              key <- got("the VRF key")(
                new PoolKeys.PostQuantum(setup, net.pq).vrfSigningKey(Path.of(skey))
              )
              _ <- IO.println(
                s"epoch $epoch: slots $first until ${first + net.epochLength}, active slot " +
                  s"coefficient ${net.coefficient}, stake $stake of $total, verification key of " +
                  s"${key.publicKey.size} bytes, $threads at once"
              )
              began <- IO.monotonic
              batches = (first until first + net.epochLength).toVector.grouped(Batch).toVector
              found <- batches.parTraverseN(threads) { batch =>
                led(batch, Nonce.Hash(nonceBytes), key, stake, total, net.f)
                  .flatTap(slots => slots.traverse_(slot => IO.println(s"led: $slot")))
              }
              ended <- IO.monotonic
              _ <- IO.println(s"decided ${net.epochLength} slots in ${(ended - began).toSeconds} s")
            yield found.flatten.sorted
          }
          _ <- IO.println(s"leader_slots: ${slots.size}")
          _ <- IO.println(s"leader_slot_list: ${slots.mkString("[", ",", "]")}")
        yield ExitCode.Success
      case _ =>
        IO.println(
          "usage: PqLeaderSlots SHELLEY_GENESIS VRF_SKEY EPOCH NONCE POOL_STAKE TOTAL_STAKE " +
            "[THREADS [FIRST_SLOT]]"
        ).as(ExitCode.Error)
