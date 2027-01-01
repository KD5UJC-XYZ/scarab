// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.NonEmptyChain
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, WordedError}
import xyz.kd5ujc.scarab.crypto.bls.BlsError
import xyz.kd5ujc.scarab.ledger.{
  LedgerDecodeError,
  MempoolProblem,
  ProviderDefect,
  TransactionDecodeProblem,
  TxDefect
}
import xyz.kd5ujc.scarab.ledger.byron.ByronError
import xyz.kd5ujc.scarab.ledger.era.{AlonzoContextError, EraTxError, IsPhase2Valid}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayLedgerPredFailure,
  ConwayRuleDefect,
  DijkstraLedgerPredFailure,
  DijkstraMempoolPredFailure,
  DijkstraRuleDefect,
  LedgerMempoolDefect,
  LedgerMempoolEra,
  ShelleyLedgerPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{Conway, Dijkstra, EraTag}
import xyz.kd5ujc.scarab.protocol.DijkstraNotYet

/** What the reference's ledger answers on a transaction, as this build computes it. Each case is an
  * answer of the reference; what this build could not decide is a [[NoVerdict]].
  */
enum TxVerdict:
  /** The rules accept the transaction, and `next` is the session after it, at the same slot. With
    * `Phase2Invalid` the transaction claimed that its scripts fail and they do: it paid its
    * collateral and did nothing else.
    */
  case Accepted(next: Session, phase2Valid: IsPhase2Valid)

  /** The rules refuse the transaction. */
  case Refused(failures: Failures)

  /** The reference's decoder refuses the transaction before any rule runs. */
  case Malformed(problem: MalformedTx)

/** Why the reference refuses a transaction: every failure its rules record, in their order. */
enum Failures:
  /** LEDGER's, of an era from Shelley to Babbage. */
  case InEarlier[E <: EraTag](
      era: LedgerMempoolEra[E],
      failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]
  )

  /** Conway's: MEMPOOL's for a submission, LEDGER's for a transaction of a block. */
  case InConway(failures: NonEmptyChain[ConwayLedgerPredFailure[Conway]])

  /** Dijkstra's MEMPOOL's, for a submission. */
  case DijkstraMempool(failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]])

  /** Dijkstra's LEDGER's, for a transaction of a block. */
  case DijkstraLedger(failures: NonEmptyChain[DijkstraLedgerPredFailure[Dijkstra]])

/** What the reference's decoder refuses in a transaction. */
enum MalformedTx extends WordedError:
  /** The bytes do not decode. */
  case Undecodable(problem: TransactionDecodeProblem)

  /** The transaction of the body hash `id` holds what the reference's decoder refuses and the
    * node's admits, met in the rules.
    */
  case Inadmissible(id: Bytes, defect: TxDefect)

  def message: String = this match
    case Undecodable(problem)     => problem.message
    case Inadmissible(id, defect) => s"tx ${id.hex}: ${defect.message}"

/** Why there is no verdict: in no case does it say anything of the transaction's validity. */
enum NoVerdict:
  /** This build's reader reached a limit of its own. */
  case Unreadable(cause: ReaderLimit)

  /** The bytes decode, but not into the types the rules read, with the hash of the body where it
    * was read. The reference has one reading, so its answer is not known.
    */
  case Projection(id: Option[Bytes], cause: EraTxError)

  /** A rule asked for the time of a slot, and the context has no answer to give. */
  case Incomplete(cause: IncompleteContext)

  /** The rules of this build ended without an answer. */
  case Defect(cause: RuleDefect)

  /** The reader or the rules threw. */
  case Thrown(cause: Throwable)

/** A limit of this build's reader that the reference's decoder does not have. */
enum ReaderLimit:
  /** The nesting of the bytes exhausts the thread's stack. */
  case Stack

  /** A budget of the CBOR reader. */
  case Budget(cause: Cbor.Error)

  /** The reader's own list of detached records, which it makes by walking the bytes, does not fit
    * them at the offset. It says nothing of the transaction.
    */
  case DetachedRecord(offset: Int)

  /** A part of the format this build does not read yet. */
  case NotYet(part: DijkstraNotYet)

/** What a context lacks of the times of slots. A slot past the end of the era history is not one:
  * the reference refuses that transaction.
  */
enum IncompleteContext:
  case NoEraHistory
  case NoClockSample(slot: BigInt)

/** What ended the rules without an answer. */
enum RuleDefect:
  /** Of LEDGER, from Shelley to Babbage. */
  case InEarlier(cause: LedgerMempoolDefect)

  /** Of Conway's MEMPOOL or LEDGER. */
  case InConway(cause: ConwayRuleDefect)

  /** Of Dijkstra's MEMPOOL or LEDGER. */
  case InDijkstra(cause: DijkstraRuleDefect)

  /** The library of the curves failed on a pool's voting key, or said of it what reading a key does
    * not ask.
    */
  case VotingKey(cause: BlsError)

  /** The rules recorded, as a failure of a script's context, an error the reference has no
    * constructor for, such as an inline datum of the state that does not read.
    */
  case ScriptContext[E <: EraTag](error: AlonzoContextError[E])

  /** The rules recorded, as MEMPOOL's failure, a problem the reference's rule does not have. */
  case Mempool(problem: MempoolProblem)

  /** A Byron payload is of the reference's grammar, and this build has no value for it. */
  case ByronReading(cause: LedgerDecodeError)

  /** A Byron rule reported what the reference's rule for the payload does not. */
  case InByron(cause: ByronError)

  /** The verifier of Byron's signatures failed. */
  case ByronProvider(cause: ProviderDefect)
