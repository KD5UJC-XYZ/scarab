// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import java.nio.file.Path
import xyz.kd5ujc.scarab.ledger.{
  FixtureExpectation,
  LedgerRulesCase,
  LedgerRulesFixture,
  LedgerRulesMain,
  LedgerRulesRun,
  LedgerRulesState,
  Selection
}
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.plutus.scalus.ScalusNativeCrypto

/** Three-way Conway `ledger-rules` cross-check over the pinned Amaru / NDC corpus: compares
  * Scarab's Conway rules (`LedgerRulesRun`), Scalus's `CardanoMutator.transitAll`, and each
  * fixture's Haskell expectation.
  *
  * Usage: `ConwayLedgerRulesCrossCheckMain <scenarios-dir> <documents-root>`
  */
object ConwayLedgerRulesCrossCheckMain extends IOApp:

  enum Outcome:
    case Accepted
    case DecodeFailed(detail: String)
    case Refused(predicates: Vector[String])
    case Unbridged(problem: EvalProblem)
    case ExecError(detail: String)

  final case class Comparison(
      id: String,
      file: String,
      expected: String,
      scarabResult: Option[String],
      scalusOutcome: Outcome
  ):
    def scarabMatchesExpected: Boolean = scarabResult.contains(expected)
    def reachedRules: Boolean = scalusOutcome match
      case Outcome.Accepted | Outcome.Refused(_) => true
      case _                                     => false
    def scalusMatchesExpected: Boolean = scalusOutcome match
      case Outcome.Accepted        => expected == LedgerRulesCase.Pass
      case Outcome.DecodeFailed(_) => expected == "DecodingFailure"
      case Outcome.Refused(names)  => expected != LedgerRulesCase.Pass && names.contains(expected)
      case Outcome.Unbridged(_)    => false
      case Outcome.ExecError(_)    => false
    def ruleAcceptRejectAgree: Boolean = (scarabResult, scalusOutcome) match
      case (Some(sc), Outcome.Accepted)   => sc == LedgerRulesCase.Pass
      case (Some(sc), Outcome.Refused(_)) => sc != LedgerRulesCase.Pass
      case _                              => false
    def acceptRejectAgree: Boolean = (scarabResult, scalusOutcome) match
      case (Some(sc), Outcome.Accepted)        => sc == LedgerRulesCase.Pass
      case (Some(sc), Outcome.Refused(_))      => sc != LedgerRulesCase.Pass
      case (Some(sc), Outcome.DecodeFailed(_)) => sc != LedgerRulesCase.Pass
      case _                                   => false

  def compareOne(
      id: String,
      file: String,
      text: String,
      documents: String => Option[String]
  ): Comparison =
    val expected = LedgerRulesFixture.expectation(file, text) match
      case Right(FixtureExpectation.Pass)            => LedgerRulesCase.Pass
      case Right(FixtureExpectation.DecodingFailure) => "DecodingFailure"
      case Right(FixtureExpectation.Failure(name))   => name
      case Left(_)                                   => "InvalidFixture"
    val scarabVerdict = LedgerRulesRun.judge(file, text, documents, PlutusBackend.default)
    val scarabCase = LedgerRulesCase(
      id,
      file,
      scarabVerdict,
      LedgerRulesFixture.expectation(file, text).toOption.flatMap(_.refusal),
      Selection.ExpectedInFailures
    )
    val scalusOutcome =
      LedgerRulesFixture.read(file, text, documents) match
        case Left(err) =>
          Outcome.Unbridged(EvalProblem.DecodeFailure("fixture", err.message))
        case Right(fixture) =>
          LedgerRulesState.build(fixture, PlutusBackend.default) match
            case Left(err) =>
              Outcome.Unbridged(EvalProblem.DecodeFailure("state", err.message))
            case Right(built) =>
              ScalusLedgerBridge.fromLedgerRulesContext(built) match
                case Left(problem) => Outcome.Unbridged(problem)
                case Right((sCtx, sState)) =>
                  ScalusLedgerBridge.decodeScalusTx(fixture.transaction) match
                    case Left(err: EvalProblem.DecodeFailure) => Outcome.DecodeFailed(err.message)
                    case Left(err)                            => Outcome.ExecError(err.message)
                    case Right(tx) =>
                      ScalusLedgerBridge.runScalusTransitAll(sCtx, sState, tx) match
                        case Left(err)            => Outcome.ExecError(err.message)
                        case Right(Right(_))      => Outcome.Accepted
                        case Right(Left(reasons)) => Outcome.Refused(reasons)
    Comparison(id, file, expected, scarabCase.result, scalusOutcome)

  def run(args: List[String]): IO[ExitCode] = args match
    case List(scenariosDir, documentsRoot) =>
      val cfg = LedgerRulesMain.Config(
        Path.of(scenariosDir),
        Path.of(documentsRoot),
        Path.of("/dev/null"),
        None,
        None,
        Selection.ExpectedInFailures
      )
      IO(ScalusNativeCrypto.ensureVerified()).flatMap {
        case Left(problem) =>
          IO.consoleForIO
            .errorln(s"native crypto verification failed: ${problem.message}")
            .as(ExitCode.Error)
        case Right(()) =>
          LedgerRulesMain.corpus[IO](cfg).flatMap {
            case Left(err) =>
              IO.consoleForIO.errorln(s"corpus error: ${err.message}").as(ExitCode(2))
            case Right(corpus) =>
              val rows = corpus.fixtures.map { (id, file, text) =>
                compareOne(id, file, text, corpus.documents.get)
              }
              val total = rows.size
              val scMatch = rows.count(_.scarabMatchesExpected)
              val scUnjudged = rows.count(_.scarabResult.isEmpty)
              val reached = rows.count(_.reachedRules)
              val rulePairwiseAgree = rows.count(_.ruleAcceptRejectAgree)
              val ruleExpectedAccept = rows.count(r => r.reachedRules && r.expected == "pass")
              val ruleAcceptedAgree =
                rows.count(r =>
                  r.reachedRules && r.expected == "pass" && r.scalusOutcome == Outcome.Accepted
                )
              val ruleExpectedRefuse = rows.count(r => r.reachedRules && r.expected != "pass")
              val ruleRefusedAgree =
                rows.count(r =>
                  r.reachedRules && r.expected != "pass" && r.scalusOutcome
                    .isInstanceOf[Outcome.Refused]
                )
              val ruleVerdictAgree = ruleAcceptedAgree + ruleRefusedAgree
              val refusalPredicateMatch =
                rows.count(r =>
                  r.reachedRules && r.expected != "pass" && r.scalusOutcome
                    .isInstanceOf[Outcome.Refused] && r.scalusMatchesExpected
                )
              val decodeExpectedMatch = rows.count(r =>
                r.scalusOutcome
                  .isInstanceOf[Outcome.DecodeFailed] && r.expected == "DecodingFailure"
              )
              val decodeUnexpected = rows.count(r =>
                r.scalusOutcome
                  .isInstanceOf[Outcome.DecodeFailed] && r.expected != "DecodingFailure"
              )
              val unbridged = rows.count(_.scalusOutcome.isInstanceOf[Outcome.Unbridged])
              val execErrors = rows.count(_.scalusOutcome.isInstanceOf[Outcome.ExecError])
              val diffs = rows.filter(r => !r.scalusMatchesExpected)
              for
                _ <- IO.println(
                  s"Amaru/NDC ledger-rules ($total fixtures): " +
                    s"scarabMatch=$scMatch/$total (unjudged=$scUnjudged); " +
                    s"scalusReachedRules=$reached (verdictAgree=$ruleVerdictAgree/$reached: " +
                    s"accept=$ruleAcceptedAgree/$ruleExpectedAccept, " +
                    s"refuse=$ruleRefusedAgree/$ruleExpectedRefuse, " +
                    s"refusalPredicateMatch=$refusalPredicateMatch/$ruleRefusedAgree, " +
                    s"refusalPredicateDiff=${ruleRefusedAgree - refusalPredicateMatch}; " +
                    s"pairwiseAgree=$rulePairwiseAgree/$reached); " +
                    s"scalusDecodeFailed=${decodeExpectedMatch + decodeUnexpected} " +
                    s"(expected=$decodeExpectedMatch, unexpected=$decodeUnexpected); " +
                    s"unbridged=$unbridged, execErrors=$execErrors"
                )
                _ <- diffs.traverse_ { r =>
                  IO.println(
                    s"  diff ${r.id} (${r.file}): expected=${r.expected}, " +
                      s"scarab=${r.scarabResult.getOrElse("<none>")}, scalus=${r.scalusOutcome}"
                  )
                }
              yield
                if scUnjudged > 0 || scMatch != total || reached == 0 || execErrors > 0 ||
                  ruleVerdictAgree != reached
                then ExitCode.Error
                else ExitCode.Success
          }
      }
    case _ =>
      IO.println("usage: ConwayLedgerRulesCrossCheckMain <scenarios-dir> <documents-root>")
        .as(ExitCode(2))
