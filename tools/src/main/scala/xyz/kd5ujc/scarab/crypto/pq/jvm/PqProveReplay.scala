// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqShim, PqShimLibrary, VrfParamsSeed}

/** Development tool: the JVM's LaV-128-FS proofs ([[LavProver]]) against gouroboros's, byte for
  * byte. The inputs are lines a Go probe over gouroboros 21e6ecb575 writes, calling
  * `VRFParams.PublicKeyObject` and `VRFParams.Prove` with the proof's 32 coins in place of
  * `crypto/rand`: `VRF-PROVE origin case seed message proof coins verdict aux`, the bytes in hex,
  * `aux` the 128-byte output then the key object, `verdict` the library's on its own proof. For
  * each line the JVM derives the key object and proves with the same coins; the line agrees where
  * the key, the output and the proof are the same bytes. The JVM's verifier and, where it is built,
  * the library of `native/pqshim` then verify the JVM's proof.
  *
  * `tools/runMain xyz.kd5ujc.scarab.crypto.pq.jvm.PqProveReplay --setup=<hex> <file.tsv>...`
  *
  * It prints one `RESULT` line per file with the counts and the JVM's median time per proof, and
  * the first difference of up to five lines that differ.
  */
object PqProveReplay extends IOApp:
  private final case class Line(
      name: String,
      seed: Bytes,
      message: Bytes,
      proof: Bytes,
      coins: Bytes,
      output: Bytes,
      key: Bytes
  )

  private def hex(s: String): Option[Bytes] = Bytes.fromHex(s).toOption

  private def line(text: String): Option[Line] = text.split('\t') match
    case Array("VRF-PROVE", _, name, seed, message, proof, coins, "1", aux) =>
      (hex(seed), hex(message), hex(proof), hex(coins), hex(aux)).mapN { (s, m, p, c, a) =>
        Line(name, s, m, p, c, a.take(Lav.OutputSize), a.drop(Lav.OutputSize))
      }
    case _ => None

  private final case class Tally(
      lines: Long = 0,
      key: Long = 0,
      output: Long = 0,
      proof: Long = 0,
      jvmVerifies: Long = 0,
      libraryAsked: Long = 0,
      libraryVerifies: Long = 0,
      millis: Vector[Long] = Vector.empty,
      differences: Vector[String] = Vector.empty
  ):
    def +(o: Tally): Tally = Tally(
      lines + o.lines,
      key + o.key,
      output + o.output,
      proof + o.proof,
      jvmVerifies + o.jvmVerifies,
      libraryAsked + o.libraryAsked,
      libraryVerifies + o.libraryVerifies,
      millis ++ o.millis,
      (differences ++ o.differences).take(5)
    )

  private def count(b: Boolean): Long = if b then 1 else 0

  /** Where two byte strings first differ, and their sizes. */
  private def firstDifference(ours: Bytes, theirs: Bytes): String =
    val at = (0 until math.min(ours.size, theirs.size))
      .find(i => ours.lift(i) != theirs.lift(i))
      .getOrElse(math.min(ours.size, theirs.size))
    s"first difference at byte $at of ${ours.size} (jvm) and ${theirs.size} (library)"

  private def judged(
      l: Line,
      params: Lav.Params,
      verifier: JvmVerifier,
      library: Option[PqShim.Network]
  ): IO[Tally] =
    IO(LavProver.vrfProve(params)(l.seed, l.message, l.coins)).timed.map { (took, proved) =>
      val key = LavProver.publicKeyObject(params)(l.seed)
      val ours = proved.toOption
      val proofSame = ours.exists(_._2 == l.proof)
      val verified = ours.map((o, p) => verifier.vrfVerify(l.key, l.message, o, p))
      val theirs = ours.flatMap((o, p) => library.map(_.vrfVerify(l.key, l.message, o, p)))
      Tally(
        lines = 1,
        key = count(key == Right(l.key)),
        output = count(ours.exists(_._1 == l.output)),
        proof = count(proofSame),
        jvmVerifies = count(verified.contains(Right(true))),
        libraryAsked = count(theirs.isDefined),
        libraryVerifies = count(theirs.contains(Right(true))),
        millis = Vector(took.toMillis),
        differences = Vector(
          s"${l.name}: ${ours.fold(proved.toString)((_, p) => firstDifference(p, l.proof))}"
        ).filterNot(_ => proofSame)
      )
    }

  private def replay(
      file: String,
      params: Lav.Params,
      verifier: JvmVerifier,
      library: Option[PqShim.Network]
  ): IO[Unit] =
    Files[IO]
      .readUtf8Lines(Path(file))
      .filter(_.nonEmpty)
      .map(line)
      .unNone
      .evalMap(judged(_, params, verifier, library))
      .compile
      .fold(Tally())(_ + _)
      .flatMap { t =>
        val sorted = t.millis.sorted
        val median = sorted.lift(sorted.size / 2).getOrElse(0L)
        IO.println(
          s"RESULT file=${Path(file).fileName} lines=${t.lines} key-same=${t.key} " +
            s"output-same=${t.output} proof-same=${t.proof} jvm-verifies=${t.jvmVerifies} " +
            s"library-asked=${t.libraryAsked} library-verifies=${t.libraryVerifies} " +
            s"median-ms=$median"
        ) *> t.differences.traverse_(d => IO.println(s"  DIFFERENCE $d"))
      }

  private val SetupFlag = "--setup="

  def run(args: List[String]): IO[ExitCode] =
    val (flags, files) = args.partition(_.startsWith(SetupFlag))
    flags.lastOption
      .flatMap(f => hex(f.drop(SetupFlag.size)))
      .flatMap(VrfParamsSeed.fromBytes) match
      case None => IO.println(s"usage: ${SetupFlag}<32 bytes in hex> <file.tsv>...").as(ExitCode(2))
      case Some(setup) =>
        val library =
          if PqShimLibrary.present then PqShimLibrary.network(setup).map(_.toOption)
          else cats.effect.Resource.pure[IO, Option[PqShim.Network]](None)
        library.use(found =>
          IO.println(s"HOST library=${found.fold("absent")(_ => PqShimLibrary.path.toString)}") *>
            IO((Lav.Params.expand(setup), JvmVerifier(setup)))
              .flatMap((params, verifier) => files.traverse_(replay(_, params, verifier, found)))
              .as(ExitCode.Success)
        )
