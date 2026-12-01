// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.preview

import cats.data.NonEmptyList
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{CollectError, Phase2, Redeemer}
import xyz.kd5ujc.scarab.ledger.era.{CollectError as EraCollectError, EraTx, IsPhase2Valid}
import xyz.kd5ujc.scarab.ledger.era.rules.{AlonzoPhase2, BabbagePhase2, ConwayPhase2, EraPhase2}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, Conway}
import xyz.kd5ujc.scarab.plutus.*

/** Typed replay observations: every evaluator failure retains its original typed payload, its trace
  * output included. Replay does not establish Haskell presentation parity, which remains required
  * under #796.
  */
object ReplayTrace:
  enum Failure:
    case Evaluator(reason: EvalFailure)

  object Failure:
    def from(reason: EvalFailure): Failure = Evaluator(reason)

  enum Result:
    case Passed(spent: ExUnits, logs: Vector[String])
    case Failed(reason: Failure, spent: ExUnits, logs: Vector[String])

    def used: ExUnits = this match
      case Passed(used, _)    => used
      case Failed(_, used, _) => used

  object Result:
    def from(result: EvalResult): Result = result match
      case EvalResult.Success(used, logs)         => Passed(used, logs)
      case EvalResult.Failure(reason, used, logs) => Failed(Failure.from(reason), used, logs)

  final case class Evaluation(redeemer: Redeemer, request: EvalRequest, result: Result)
  final case class Refusal(redeemer: Redeemer, request: EvalRequest, reason: Failure)

  enum Outcome:
    case Passed(executions: Vector[Evaluation])
    case Failed(executions: Vector[Evaluation], failures: Vector[Refusal])
    case Unavailable(
        executions: Vector[Evaluation],
        redeemer: Redeemer,
        reason: EvalFailure.Unsupported
    )
    case Collection(errors: Vector[CollectError])

    /** A Conway transaction's scripts not collected, with the era's collection's failures. */
    case ConwayCollection(errors: NonEmptyList[EraCollectError[Conway]])

    /** An Alonzo transaction's scripts not collected, with the era's collection's failures. */
    case AlonzoCollection(errors: NonEmptyList[EraCollectError[Alonzo]])

    /** A Babbage transaction's scripts not collected, with the era's collection's failures. */
    case BabbageCollection(errors: NonEmptyList[EraCollectError[Babbage]])

    def evaluations: Vector[Evaluation] = this match
      case Passed(es)            => es
      case Failed(es, _)         => es
      case Unavailable(es, _, _) => es
      case Collection(_) | ConwayCollection(_) | AlonzoCollection(_) | BabbageCollection(_) =>
        Vector.empty

  final case class Transaction(id: Bytes, slot: BigInt, isValid: Boolean, outcome: Outcome)

  /** What the scripts of a transaction came to, once collected. */
  private def ran(outcome: Phase2.Outcome): Outcome =
    def report(r: Phase2.Report): Vector[Evaluation] =
      r.evaluations.map(e => Evaluation(e.redeemer, e.request, Result.from(e.result)))
    outcome match
      case Phase2.Outcome.Passed(r) => Outcome.Passed(report(r))
      case Phase2.Outcome.Failed(r, failures) =>
        Outcome.Failed(
          report(r),
          failures.toVector.map(f => Refusal(f.redeemer, f.request, Failure.from(f.reason)))
        )
      case Phase2.Outcome.Unavailable(r, redeemer, reason) =>
        Outcome.Unavailable(report(r), redeemer, reason)

  def from(observed: Phase2.Observation): Transaction =
    val outcome = observed.outcome.fold(errors => Outcome.Collection(errors.toVector), ran)
    Transaction(observed.tx.body.id, observed.slot, observed.tx.isValid, outcome)

  /** A Conway transaction's observation, from the era's transaction (`ConwayPhase2.Observation`).
    */
  def from(observed: ConwayPhase2.Observation): Transaction =
    Transaction(
      ConwayPhase2.txId(observed.tx),
      observed.slot,
      EraTx.conway.isValid(observed.tx) == IsPhase2Valid.Phase2Valid,
      observed.outcome.fold(Outcome.ConwayCollection(_), ran)
    )

  /** An Alonzo transaction's observation, from the era's transaction (`EraPhase2.Observation`). */
  def fromAlonzo(observed: EraPhase2.Observation[Alonzo]): Transaction =
    Transaction(
      AlonzoPhase2.txId(observed.tx),
      observed.slot,
      EraTx.alonzo.isValid(observed.tx) == IsPhase2Valid.Phase2Valid,
      observed.outcome.fold(Outcome.AlonzoCollection(_), ran)
    )

  /** A Babbage transaction's observation, from the era's transaction (`EraPhase2.Observation`). */
  def fromBabbage(observed: EraPhase2.Observation[Babbage]): Transaction =
    Transaction(
      BabbagePhase2.txId(observed.tx),
      observed.slot,
      EraTx.babbage.isValid(observed.tx) == IsPhase2Valid.Phase2Valid,
      observed.outcome.fold(Outcome.BabbageCollection(_), ran)
    )

  /** These are reached transaction observations and all executed scripts, rather than the old
    * short-circuiting machine's completed prefix. Invalid transactions and failed scripts have
    * separate counts: one invalid transaction may contain several failing scripts.
    */
  final case class Counts(
      reachedTransactions: Long = 0,
      evaluatedScripts: Long = 0,
      failedTransactions: Long = 0,
      failedScripts: Long = 0,
      unavailableTransactions: Long = 0,
      collectionFailures: Long = 0,
      used: ExUnits = ExUnits.zero
  ):
    def add(transaction: Transaction): Counts =
      val evaluations = transaction.outcome.evaluations
      copy(
        reachedTransactions = reachedTransactions + 1,
        evaluatedScripts = evaluatedScripts + evaluations.size,
        failedTransactions = failedTransactions + (transaction.outcome match
          case Outcome.Failed(_, _) => 1
          case _                    => 0),
        failedScripts = failedScripts + evaluations.count(_.result.isInstanceOf[Result.Failed]),
        unavailableTransactions = unavailableTransactions + (transaction.outcome match
          case Outcome.Unavailable(_, _, _) => 1
          case _                            => 0),
        collectionFailures = collectionFailures + (transaction.outcome match
          case Outcome.Collection(_) | Outcome.ConwayCollection(_) | Outcome.AlonzoCollection(_) |
              Outcome.BabbageCollection(_) =>
            1
          case _ => 0),
        used = evaluations.foldLeft(used)((total, e) => total + e.result.used)
      )

    def add(transactions: Vector[Transaction]): Counts = transactions.foldLeft(this)(_.add(_))

  enum Difference:
    case TransactionCount(expected: Int, actual: Int)
    case TransactionAt(index: Int, expected: Transaction, actual: Transaction)

  def compare(expected: Vector[Transaction], actual: Vector[Transaction]): Option[Difference] =
    if expected.size != actual.size then
      Some(Difference.TransactionCount(expected.size, actual.size))
    else
      expected.zip(actual).zipWithIndex.collectFirst {
        case ((left, right), index) if left != right =>
          Difference.TransactionAt(index, left, right)
      }
