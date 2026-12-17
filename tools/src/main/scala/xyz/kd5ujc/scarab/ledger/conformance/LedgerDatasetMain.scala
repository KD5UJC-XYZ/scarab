// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.conformance

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.ledger.conformance.CertificateRules.{Failure, Inputs, Outcome, Rule}

/** Writes Scarab's results for the certificate rules of r2rationality/cardano-ledger-dataset
  * (`CERT`, `CERTS`, `DELEG`, `POOL`, `GOVCERT` and `PRE-CERT`) in the form the dataset's
  * `scripts/verify.py` scores: one directory per case under `<actual>/<rule>/<case>/`, holding the
  * successor state (`state.<type>.cbor`), an empty `rejected`, or an `unsupported` or `error`
  * diagnostic ([[CertificateRules]]). It reads only each case's `input/`.
  *
  * Arguments: the corpus's `dataset/conway` directory, the results directory to create (it must not
  * exist), and optionally the rules to run by their dataset names (all six by default). Then run
  * `verify.py <corpus> --actual <results> --implementation scarab --preview --rule ...` with the
  * same rules. A report, never a gate: the expectations follow the Agda specification, not the
  * reference Scarab follows, and nothing here is part of CI.
  */
object LedgerDatasetMain extends IOApp:
  enum Problem extends DomainError:
    case Arguments
    case UnknownRule(name: String)
    case Exists(directory: Path)
    case NoRule(directory: Path)
    case EmptyRule(directory: Path)

    def message: String = this match
      case Arguments =>
        "usage: LedgerDatasetMain <dataset/conway> <results-dir> [DELEG|POOL|GOVCERT|CERT|PRE-CERT|CERTS ...]"
      case UnknownRule(name) => s"$name is not one of the certificate rules this runs"
      case Exists(dir)       => s"$dir exists: the results go in a new directory"
      case NoRule(dir)       => s"incomplete: no directory $dir"
      case EmptyRule(dir)    => s"incomplete: no cases in $dir"

  private final case class Config(corpus: Path, actual: Path, rules: Vector[Rule])

  private def config(args: List[String]): Either[Problem, Config] = args match
    case corpus :: actual :: names =>
      names.toVector
        .traverse(n => Rule.of(n).toRight(Problem.UnknownRule(n)))
        .map(rs =>
          Config(
            Path.of(corpus),
            Path.of(actual),
            if rs.isEmpty then Rule.values.toVector else rs.distinct
          )
        )
    case _ => Left(Problem.Arguments)

  /** A case: its directory and its name, which `verify.py` files without `valid` or `invalid`. */
  private final case class Case(directory: Path, name: String)

  private def cases(corpus: Path, rule: Rule): IO[Either[Problem, Vector[Case]]] =
    val root = corpus.resolve(rule.directory)
    IO.blocking(Files.isDirectory(root)).flatMap {
      case false => IO.pure(Left(Problem.NoRule(root)))
      case true =>
        Vector("valid", "invalid")
          .traverse(kind =>
            IO.blocking {
              val dir = root.resolve(kind)
              if Files.isDirectory(dir) then
                scala.util.Using.resource(Files.list(dir))(
                  _.iterator.asScala.filter(Files.isDirectory(_)).toVector.sorted
                )
              else Vector.empty
            }
          )
          .map(_.flatten.map(d => Case(d, d.getFileName.toString)))
          .map(cs => Either.cond(cs.nonEmpty, cs, Problem.EmptyRule(root)))
    }

  private def readOptional(file: Path): IO[Option[Bytes]] =
    IO.blocking(Files.isRegularFile(file))
      .ifM(IO.blocking(Some(Bytes.wrap(Files.readAllBytes(file)))), IO.pure(None))

  /** The case's inputs, its `input/` files of the rule's roles; a missing environment or state is a
    * failure of the case, and a signal is [[CertificateRules]]'s to require.
    */
  private def outcome(rule: Rule, c: Case): IO[Outcome] =
    val input = c.directory.resolve("input")
    (
      readOptional(input.resolve(s"environment.${rule.environmentType}.cbor")),
      readOptional(input.resolve(s"state.${rule.stateType}.cbor")),
      rule.signalType.traverse(t => readOptional(input.resolve(s"signal.$t.cbor"))).map(_.flatten)
    ).mapN { (env, state, signal) =>
      (env, state)
        .mapN((e, s) => CertificateRules.run(rule, Inputs(e, s, signal)))
        .getOrElse(
          Outcome.Failed(Failure.MissingInput(rule))
        )
    }

  /** The file of `outcome` and its contents. */
  private def file(rule: Rule, outcome: Outcome): (String, Bytes) = outcome match
    case Outcome.Accepted(state) => rule.stateFile -> state
    case Outcome.Rejected        => "rejected" -> Bytes.empty
    case Outcome.Skipped(cause) =>
      "unsupported" -> Bytes.wrap(cause.message.getBytes(StandardCharsets.UTF_8))
    case Outcome.Failed(cause) =>
      "error" -> Bytes.wrap(cause.message.getBytes(StandardCharsets.UTF_8))

  /** How a rule's cases came out. */
  final case class Tally(accepted: Int, rejected: Int, unsupported: Int, failed: Int):
    def add(o: Outcome): Tally = o match
      case Outcome.Accepted(_) => copy(accepted = accepted + 1)
      case Outcome.Rejected    => copy(rejected = rejected + 1)
      case Outcome.Skipped(_)  => copy(unsupported = unsupported + 1)
      case Outcome.Failed(_)   => copy(failed = failed + 1)
    def total: Int = accepted + rejected + unsupported + failed

  private def runRule(c: Config, rule: Rule, all: Vector[Case]): IO[Tally] =
    all.foldLeftM(Tally(0, 0, 0, 0)) { (tally, k) =>
      for
        o <- outcome(rule, k)
        (name, contents) = file(rule, o)
        dir = c.actual.resolve(rule.directory).resolve(k.name)
        _ <- IO.blocking {
          Files.createDirectories(dir)
          Files.write(dir.resolve(name), contents.toArray)
        }
      yield tally.add(o)
    }

  def run(args: List[String]): IO[ExitCode] =
    config(args) match
      case Left(p) => IO.println(p.message).as(ExitCode.Error)
      case Right(c) =>
        IO.blocking(Files.exists(c.actual)).flatMap {
          case true => IO.println(Problem.Exists(c.actual).message).as(ExitCode.Error)
          case false =>
            c.rules.traverse(r => cases(c.corpus, r).map(_.map(r -> _))).map(_.sequence).flatMap {
              case Left(p) => IO.println(p.message).as(ExitCode.Error)
              case Right(found) =>
                for
                  tallies <- found.traverse((r, cs) => runRule(c, r, cs).map(t => (r, cs.size, t)))
                  _ <- IO.println("rule\tcases\taccepted\trejected\tunsupported\terror")
                  _ <- tallies.traverse_((r, n, t) =>
                    IO.println(
                      s"${r.name}\t$n\t${t.accepted}\t${t.rejected}\t${t.unsupported}\t${t.failed}"
                    )
                  )
                  complete = tallies.forall((_, n, t) => n == t.total)
                  _ <- IO.println(
                    if complete then "every case written" else "incomplete: cases unwritten"
                  )
                yield if complete then ExitCode.Success else ExitCode.Error
            }
        }
