// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{ExitCode, IO, IOApp}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.{PqCrypto, PqShim, PqShimLibrary, PqVrfKey}
import xyz.kd5ujc.scarab.crypto.pq.jvm.{JvmVerifier, Lav, LavProver}
import xyz.kd5ujc.scarab.crypto.vrf.{
  Draft03Prover,
  PraosLeaderThreshold as Leader,
  PraosVrfCertificate as Vrf,
  VrfSigningFailure,
  VrfSigningKey
}
import xyz.kd5ujc.scarab.ledger.{ForgeError, GenesisPqCrypto, Nonce, VrfCert}

/** Development tool: one epoch's leader schedule of a pool on a post-quantum network, decided by
  * Scarab's forger check ([[Leadership.check]]) twice: with the pool's VRF key evaluated by the
  * library of `native/pqshim` (which proves to get an output), and with the same key on the JVM
  * ([[LavProver]]: the output alone, a proof only for a won slot). For every slot the two outputs
  * must be the same bytes and the two decisions the same; each won slot's JVM proof is verified by
  * the library, and the library's proof by the JVM ([[JvmVerifier]]). The JVM's proof coins are the
  * Blake2b-256 of the key seed and the input, so a run is reproducible; the library draws its own.
  *
  * `tools/runMain xyz.kd5ujc.scarab.node.forge.PqScheduleCompare SHELLEY_GENESIS VRF_SKEY EPOCH NONCE POOL_STAKE TOTAL_STAKE [THREADS]`
  *
  * The arguments are those of Dingo's `leader schedule calculated` line (`epoch`, `epoch_nonce`,
  * `pool_stake`, `total_stake`), the epoch starting at `EPOCH` times the genesis's epoch length. It
  * prints a `SCHEDULE` line with the counts and each implementation's slots in the form of Dingo's
  * `leader_slot_list`, and a `DIFFERENCE` line per slot where they differ. Not for production use.
  */
object PqScheduleCompare extends IOApp:
  private def failed[A](what: String, why: Any): IO[A] =
    IO.raiseError(new IllegalArgumentException(s"$what: $why"))

  private def got[E, A](what: String)(result: Either[E, A]): IO[A] =
    result.fold(failed(what, _), IO.pure)

  private def wanted[A](what: String)(result: Option[A]): IO[A] =
    result.fold(failed[A](what, "missing or malformed"))(IO.pure)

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

  /** The pool's VRF key evaluated on the JVM. */
  private final class JvmKey(params: Lav.Params, seed: Bytes, key: LavProver.ProvingKey)(
      val publicKey: Bytes
  ) extends VrfSigningKey:
    def toBytes: Bytes = seed
    def output(alpha: Bytes): Either[VrfSigningFailure, Bytes] =
      Right(LavProver.outputBytes(LavProver.evaluate(key, alpha)))
    def prove(alpha: Bytes): Either[VrfSigningFailure, Draft03Prover.Proved] =
      LavProver
        .vrfProve(params)(seed, alpha, Blake2b.hash256.hash(seed ++ alpha))
        .bimap(PqVrfKey.Failure.Library(_), (output, proof) => Draft03Prover.Proved(proof, output))
    def sameKey(other: VrfSigningKey): Boolean = other.publicKey == publicKey
    def forget(): Unit = ()

  /** What the two keys make of one slot. */
  private final case class Slot(
      slot: BigInt,
      outputsSame: Boolean,
      library: Option[VrfCert],
      jvm: Option[VrfCert],
      jvmProofInLibrary: Option[Either[PqShim.Failure, Boolean]],
      libraryProofInJvm: Option[Either[PqShim.Failure, Boolean]]
  ):
    def agrees: Boolean =
      outputsSame && library.isDefined == jvm.isDefined &&
        library.map(_.output) == jvm.map(_.output) &&
        jvmProofInLibrary.forall(_ == Right(true)) && libraryProofInJvm.forall(_ == Right(true))

  private def led(result: Either[ForgeError, VrfCert]): Either[ForgeError, Option[VrfCert]] =
    result match
      case Right(cert)                   => Right(Some(cert))
      case Left(ForgeError.NotLeader(_)) => Right(None)
      case Left(other)                   => Left(other)

  private def alphaOf(slot: BigInt, nonce: Bytes): Option[Bytes] =
    (for
      n <- Vrf.Hash32.fromBytes(nonce)
      s <- Vrf.Slot.fromBigInt(slot)
      input <- Vrf.Input.create(s, n)
      alpha <- Vrf.alpha(input)
    yield alpha).toOption

  /** Which implementation evaluated the key. */
  private enum Side:
    case Library
    case Jvm

  /** Why a slot was not decided. */
  private enum Undecided:
    case NoInput(slot: BigInt)
    case NoOutput(slot: BigInt, cause: VrfSigningFailure)
    case Refused(slot: BigInt, side: Side, cause: ForgeError)

  private def decided(
      slot: BigInt,
      nonce: Bytes,
      keys: (VrfSigningKey, VrfSigningKey),
      stake: BigInt,
      total: BigInt,
      f: Leader.Fraction,
      library: PqShim.Network,
      jvm: JvmVerifier
  ): Either[Undecided, Slot] =
    val (theirs, ours) = keys
    def check(key: VrfSigningKey, side: Side) =
      led(Leadership.check(slot, Nonce.Hash(nonce), key, stake, total, f))
        .leftMap(Undecided.Refused(slot, side, _))
    for
      alpha <- alphaOf(slot, nonce).toRight(Undecided.NoInput(slot))
      outputs <- (theirs.output(alpha), ours.output(alpha)).tupled
        .leftMap(Undecided.NoOutput(slot, _))
      l <- check(theirs, Side.Library)
      j <- check(ours, Side.Jvm)
    yield Slot(
      slot,
      outputs._1 == outputs._2,
      l,
      j,
      j.map(c => library.vrfVerify(theirs.publicKey, alpha, c.output, c.proof)),
      l.map(c => jvm.vrfVerify(theirs.publicKey, alpha, c.output, c.proof))
    )

  def run(args: List[String]): IO[ExitCode] =
    args match
      case genesis :: skey :: epochText :: nonceText :: stakeText :: totalText :: rest =>
        for
          net <- network(Path.of(genesis))
          epoch <- wanted("EPOCH")(epochText.toIntOption.map(BigInt(_)))
          nonce <- wanted("NONCE")(Bytes.fromHex(nonceText).toOption.filter(_.size == 32))
          stake <- wanted("POOL_STAKE")(Either.catchNonFatal(BigInt(stakeText)).toOption)
          total <- wanted("TOTAL_STAKE")(Either.catchNonFatal(BigInt(totalText)).toOption)
          processors <- IO(Runtime.getRuntime.availableProcessors)
          threads = rest.headOption.flatMap(_.toIntOption).filter(_ > 0).getOrElse(processors)
          first = epoch * net.epochLength
          made <- PqShimLibrary.network(net.pq.vrfParamsSeed).use { found =>
            for
              library <- got("the library")(found)
              theirs <- got("the VRF key")(
                new PoolKeys.PostQuantum(library, net.pq).vrfSigningKey(Path.of(skey))
              )
              params <- IO(Lav.Params.expand(net.pq.vrfParamsSeed))
              seed = theirs.toBytes
              proving <- wanted("the JVM key")(LavProver.provingKey(params, seed))
              publicKey <- got("the JVM key object")(LavProver.publicKeyObject(params)(seed))
              ours = JvmKey(params, seed, proving)(publicKey)
              _ <- IO.raiseUnless(publicKey == theirs.publicKey)(
                new IllegalStateException("the JVM's key object is not the library's")
              )
              verifier <- IO(JvmVerifier(net.pq.vrfParamsSeed))
              _ <- IO.println(
                s"epoch $epoch: slots $first until ${first + net.epochLength}, stake $stake of " +
                  s"$total, $threads at once"
              )
              slots <- (first until first + net.epochLength).toVector
                .grouped(25)
                .toVector
                .parTraverseN(threads)(batch =>
                  IO(
                    batch.traverse(s =>
                      decided(s, nonce, (theirs, ours), stake, total, net.f, library, verifier)
                    )
                  ).flatMap(got("a slot")(_))
                )
            yield slots.flatten
          }
          libraryLed = made.filter(_.library.isDefined).map(_.slot)
          jvmLed = made.filter(_.jvm.isDefined).map(_.slot)
          _ <- IO.println(
            s"SCHEDULE epoch=$epoch slots=${made.size} " +
              s"outputs-same=${made.count(_.outputsSame)} agree=${made.count(_.agrees)} " +
              s"jvm-proofs-in-library=${made.count(_.jvmProofInLibrary.contains(Right(true)))}/" +
              s"${made.count(_.jvm.isDefined)} " +
              s"library-proofs-in-jvm=${made.count(_.libraryProofInJvm.contains(Right(true)))}/" +
              s"${made.count(_.library.isDefined)} " +
              s"library=${libraryLed.mkString("[", ",", "]")} jvm=${jvmLed.mkString("[", ",", "]")}"
          )
          _ <- made.filterNot(_.agrees).traverse_(s => IO.println(s"  DIFFERENCE $s"))
        yield if made.forall(_.agrees) then ExitCode.Success else ExitCode.Error
      case _ =>
        IO.println(
          "usage: PqScheduleCompare SHELLEY_GENESIS VRF_SKEY EPOCH NONCE POOL_STAKE TOTAL_STAKE " +
            "[THREADS]"
        ).as(ExitCode(2))
