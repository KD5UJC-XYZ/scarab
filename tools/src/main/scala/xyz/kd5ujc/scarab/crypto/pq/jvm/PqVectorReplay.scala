// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  PqKind,
  PqObject,
  PqShim,
  PqShimLibrary,
  PqVerifier,
  VrfParamsSeed
}

/** Development tool: the JVM's post-quantum verifications ([[JvmVerifier]], [[FnDsa512]]) on
  * recorded inputs and gouroboros's verdicts on them, and the library of `native/pqshim` on the
  * same where it is built. The inputs are tab-separated lines written by a Go probe over gouroboros
  * 21e6ecb575, go-fn-dsa v0.3.0 and circl v1.6.5: `scheme origin case key message signature context
  * verdict aux`, the bytes in hex, the verdict `1`, `0`, `E` (an error: malformed) or `P` (the
  * library gave no verdict), `aux` the KES period as 8 bytes. `scheme` is `OBJECT` (key and
  * signature objects, `VerifyObject`), `KES` (a raw root key and a signature object,
  * `KESVerifyObject`), `VRF` (a key object, the VRF input, a proof object and the 128-byte output
  * in `aux`, `VRFParams.Verify`), or a signature scheme with raw key and signature: `FN-DSA-512`,
  * `ML-DSA-44` or `SLH-DSA-SHA2-128s`. Key generation lines are skipped, and so are raw ML-DSA and
  * SLH-DSA lines with a context, which no object carries. VRF lines are verified with the setup of
  * `--setup=<hex>`, all zeros if it is not given.
  *
  * `tools/runMain xyz.kd5ujc.scarab.crypto.pq.jvm.PqVectorReplay [--setup=<hex>] <file.tsv>...`
  *
  * It prints one `RESULT` line per file, scheme and origin with the number of lines, how many the
  * JVM and the library answer as gouroboros did, and, for the lines gouroboros accepts, the same
  * with one byte of the signature (the proof), of the message or of a VRF output changed: how many
  * the JVM refuses and how many it answers as the library does. Up to five lines where they differ
  * follow.
  */
object PqVectorReplay extends IOApp:
  private enum Expected:
    case Verdict(valid: Boolean)
    case Malformed
    case NoVerdict

  /** What a line asks: `VerifyObject`, `KESVerifyObject`, `VRFParams.Verify`, or a raw signature of
    * the scheme `alg`.
    */
  private enum Question:
    case Object
    case Kes
    case Vrf
    case Raw(alg: Int)
    case KeyGeneration

  private final case class Line(
      question: Question,
      scheme: String,
      origin: String,
      name: String,
      key: Bytes,
      message: Bytes,
      signature: Bytes,
      context: Bytes,
      expected: Expected,
      aux: Bytes
  )

  private def hex(s: String): Option[Bytes] = Bytes.fromHex(s).toOption

  private def line(text: String): Option[Line] = text.split('\t') match
    case Array(scheme, origin, name, key, message, signature, context, verdict, aux*) =>
      for
        q <- (scheme, origin) match
          case (_, "keygen")            => Some(Question.KeyGeneration)
          case ("OBJECT", _)            => Some(Question.Object)
          case ("KES", _)               => Some(Question.Kes)
          case ("VRF", _)               => Some(Question.Vrf)
          case ("FN-DSA-512", _)        => Some(Question.Raw(0xf001))
          case ("ML-DSA-44", _)         => Some(Question.Raw(0x0001))
          case ("SLH-DSA-SHA2-128s", _) => Some(Question.Raw(0x0004))
          case _                        => None
        k <- hex(key)
        m <- hex(message)
        s <- hex(signature)
        c <- hex(context)
        a <- hex(aux.headOption.getOrElse(""))
        e <- verdict match
          case "1" => Some(Expected.Verdict(true))
          case "0" => Some(Expected.Verdict(false))
          case "E" => Some(Expected.Malformed)
          case "P" => Some(Expected.NoVerdict)
          case _   => None
      yield Line(q, scheme, origin, name, k, m, s, c, e, a)
    case _ => None

  private def obj(alg: Int, kind: Int, body: Bytes): Bytes =
    Bytes.wrap(Array[Byte](1, (alg >> 8).toByte, alg.toByte, kind.toByte)) ++ body

  /** A raw key and signature as objects, where objects carry them: no context, and the sizes of the
    * scheme (a raw verifier answers "no" to a signature of another size, an object refuses it).
    */
  private def objects(l: Line, alg: Int): Option[(Bytes, Bytes)] =
    val (key, signature) = (obj(alg, 1, l.key), obj(alg, 2, l.signature))
    Option.when(
      l.context.isEmpty && PqObject.parseAs(key, PqKind.PublicKey).isRight &&
        PqObject.parseAs(signature, PqKind.Signature).isRight
    )((key, signature))

  /** The question a line asks, of a verifier. */
  private def asked(l: Line, verifier: PqVerifier): Option[Either[PqShim.Failure, Boolean]] =
    l.question match
      case Question.Object => Some(verifier.verifyObject(l.key, l.message, l.signature))
      case Question.Kes =>
        l.aux
          .bigEndian(0, 8)
          .map(period => verifier.kesVerifyObject(l.key, period, l.message, l.signature))
      case Question.Vrf => Some(verifier.vrfVerify(l.key, l.message, l.aux, l.signature))
      case Question.Raw(alg) =>
        objects(l, alg).map((k, s) => verifier.verifyObject(k, l.message, s))
      case Question.KeyGeneration => None

  /** The JVM's answer; to a raw FN-DSA-512 line, that of the raw verifier, as the probe asked it.
    */
  private def jvm(l: Line, verifier: JvmVerifier): Option[Either[PqShim.Failure, Boolean]] =
    l.question match
      case Question.Raw(0xf001) =>
        Some(Right(FnDsa512.verdict(l.key, l.context, l.message, l.signature).isRight))
      case _ => asked(l, verifier)

  /** Whether an answer is gouroboros's; where the library gave none, the answer must be "no". */
  private def agrees(answer: Either[PqShim.Failure, Boolean], expected: Expected): Boolean =
    (answer, expected) match
      case (Right(v), Expected.Verdict(e))                      => v == e
      case (Left(PqShim.Failure.Malformed), Expected.Malformed) => true
      case (Right(false), Expected.NoVerdict)                   => true
      case _                                                    => false

  /** `l` with one byte of its signature changed, past an object's header, and with one byte of its
    * message changed, and of a VRF line's output, the positions taken from the line's ordinal `n`.
    */
  private def changed(l: Line, n: Long): Vector[Line] =
    val skip = l.question match
      case Question.Object | Question.Kes | Question.Vrf => 4
      case Question.Raw(_) | Question.KeyGeneration      => 0
    def flip(b: Bytes, from: Int): Bytes =
      val at = from + (n % math.max(1, b.size - from)).toInt
      b.take(at) ++ Bytes.wrap(Array((b.lift(at).fold(0)(_ ^ 1)).toByte)) ++ b.drop(at + 1)
    val output = l.question match
      case Question.Vrf => Vector(l.copy(aux = flip(l.aux, 0)))
      case Question.Object | Question.Kes | Question.Raw(_) | Question.KeyGeneration => Vector.empty
    Vector(l.copy(signature = flip(l.signature, skip)), l.copy(message = flip(l.message, 0))) ++
      output

  private final case class Tally(
      lines: Long = 0,
      jvm: Long = 0,
      library: Long = 0,
      asked: Long = 0,
      changed: Long = 0,
      changedRefused: Long = 0,
      changedAsked: Long = 0,
      changedSame: Long = 0,
      differences: Vector[String] = Vector.empty
  ):
    def +(other: Tally): Tally =
      Tally(
        lines + other.lines,
        jvm + other.jvm,
        library + other.library,
        asked + other.asked,
        changed + other.changed,
        changedRefused + other.changedRefused,
        changedAsked + other.changedAsked,
        changedSame + other.changedSame,
        (differences ++ other.differences).take(5)
      )

  private def count(b: Boolean): Long = if b then 1 else 0

  private def judged(
      l: Line,
      n: Long,
      verifier: JvmVerifier,
      library: Option[PqShim.Network]
  ): Option[Tally] =
    def theirs(of: Line) = library.flatMap(asked(of, _))
    jvm(l, verifier).map { ours =>
      val jvmAgrees = agrees(ours, l.expected)
      val libraryAgrees = theirs(l).exists(agrees(_, l.expected))
      val mutants = l.expected match
        case Expected.Verdict(true)                                            => changed(l, n)
        case Expected.Verdict(false) | Expected.Malformed | Expected.NoVerdict => Vector.empty
      val answers = mutants.flatMap(c => jvm(c, verifier).map(j => (j, theirs(c))))
      Tally(
        lines = 1,
        jvm = count(jvmAgrees),
        library = count(libraryAgrees),
        asked = count(theirs(l).isDefined),
        changed = answers.size.toLong,
        changedRefused = answers.count((j, _) => j != Right(true)).toLong,
        changedAsked = answers.count((_, t) => t.isDefined).toLong,
        changedSame = answers.count((j, t) => t.contains(j)).toLong,
        differences = Vector(
          s"${l.name}: expected ${l.expected}, jvm $ours, library ${theirs(l)}"
        ).filterNot(_ => jvmAgrees && (theirs(l).isEmpty || libraryAgrees)) ++
          answers.collect {
            case (j, t) if j == Right(true) || t.exists(_ != j) =>
              s"${l.name} changed: jvm $j, library $t"
          }
      )
    }

  private def replay(
      file: String,
      verifier: JvmVerifier,
      library: Option[PqShim.Network]
  ): IO[Unit] =
    Files[IO]
      .readUtf8Lines(Path(file))
      .filter(_.nonEmpty)
      .mapChunks(_.map(text => line(text)))
      .unNone
      .zipWithIndex
      .parEvalMapUnordered(Runtime.getRuntime.availableProcessors())((l, n) =>
        IO(judged(l, n, verifier, library).map(t => (l.scheme, l.origin) -> t))
      )
      .unNone
      .fold(Map.empty[(String, String), Tally])((m, kt) =>
        m.updated(kt._1, m.getOrElse(kt._1, Tally()) + kt._2)
      )
      .evalMap(m =>
        m.toVector.sortBy(_._1).traverse_ { case ((scheme, origin), t) =>
          IO.println(
            s"RESULT file=${Path(file).fileName} scheme=$scheme origin=$origin lines=${t.lines} " +
              s"jvm-agrees=${t.jvm} library-asked=${t.asked} library-agrees=${t.library} " +
              s"changed=${t.changed} jvm-refuses=${t.changedRefused} " +
              s"library-asked=${t.changedAsked} same=${t.changedSame}"
          ) *> t.differences.traverse_(d => IO.println(s"  DIFFERENCE $d"))
        }
      )
      .compile
      .drain

  private val SetupFlag = "--setup="

  def run(args: List[String]): IO[ExitCode] =
    val (flags, files) = args.partition(_.startsWith(SetupFlag))
    val setup = flags.lastOption
      .fold(Some(Bytes.wrap(new Array[Byte](VrfParamsSeed.Size))))(f => hex(f.drop(SetupFlag.size)))
      .flatMap(VrfParamsSeed.fromBytes)
    setup.fold(IO.println(s"usage: ${SetupFlag}<32 bytes in hex>").as(ExitCode(2))) { s =>
      val library =
        if PqShimLibrary.present then PqShimLibrary.network(s).map(_.toOption)
        else cats.effect.Resource.pure[IO, Option[PqShim.Network]](None)
      library.use(found =>
        IO.println(s"HOST library=${found.fold("absent")(_ => PqShimLibrary.path.toString)}") *>
          IO(JvmVerifier(s))
            .flatMap(verifier => files.traverse_(replay(_, verifier, found)))
            .as(ExitCode.Success)
      )
    }
