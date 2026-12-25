// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.ledger.{Header, PeerError, TxsTotals}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

/** The node's chain-extension rule: the state after `header` /`block`, or a [[ValidationError]].
  * Two outcomes are no verdict on the block: a [[xyz.kd5ujc.scarab.ledger.StorageError]] and a
  * [[xyz.kd5ujc.scarab.ledger.ChainError.StateOutOfRange]] (the ledger state left the range of its
  * types, which stops the node as the reference's `compactCoinOrError` does).
  */
trait BlockRules[F[_], S]:
  def apply(state: S, header: Header, block: Bytes)(using
      cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.ValidationError],
      cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.StorageError],
      cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.ChainError]
  ): F[S]

object BlockRules:
  /** Build a rule whose failures are supplied when it is applied, never when it is built. */
  def from[F[_], S](
      run: (S, Header, Bytes) => (
          cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.ValidationError],
          cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.StorageError],
          cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.ChainError]
      ) ?=> F[S]
  ): BlockRules[F, S] = new BlockRules[F, S]:
    def apply(state: S, header: Header, block: Bytes)(using
        cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.ValidationError],
        cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.StorageError],
        cats.mtl.Raise[F, xyz.kd5ujc.scarab.ledger.ChainError]
    ): F[S] = run(state, header, block)

/** Why the node has no verdict on a block: its own implementation could not judge it. None of these
  * is a refusal of the block by the protocol's rules, so nobody is blamed for it.
  */
enum BlockNoVerdict:
  /** The evaluator cannot evaluate a script of the block at `point` (`LedgerFailure.Unavailable`).
    */
  case Evaluation(
      point: ChainSync.Point,
      unavailable: xyz.kd5ujc.scarab.ledger.LedgerFailure.Unavailable
  )

  /** The evaluator cannot evaluate a script of a Conway or Dijkstra block that the era rules could
    * not name by its transaction and redeemer (`ScriptVerdictUnavailable`), which the script they
    * ran never is: a named one is an [[Evaluation]].
    */
  case ScriptUnavailable(cause: xyz.kd5ujc.scarab.ledger.era.ScriptVerdictUnavailable)

  /** The node's two readings of a Dijkstra block's bytes disagree, or a value its decoder's bounds
    * rule out came of them (`DijkstraBlockDefect.Projection`): a defect of its own decoders.
    */
  case Projection(cause: xyz.kd5ujc.scarab.ledger.era.EraTxError)

  /** A crypto provider failed on the block (`VerificationDefect`). */
  case Verification(defect: xyz.kd5ujc.scarab.ledger.VerificationDefect)

  /** A quantity of the ledger state the block's rules convert is outside its implementation type
    * (`ChainError.StateOutOfRange`). The specification gives no verdict (`Coin` is a natural
    * number); only a malformed genesis reaches it: a Conway genesis deposit outside `Word64` at the
    * upgrade into Conway, or an epoch of 2^32 slots or more for the transition counter (#573, ADR
    * 0017's amendment of 2026-11-07). A Leios snapshot state SNAP finds no committee for
    * (`ChainError.LeiosCommittee`) is no verdict the same way, and so is a governance record that
    * does not read into the era's where the tick reads it, entering Dijkstra or Alonzo or at a
    * Conway epoch boundary (`ChainError.GovRecord`).
    */
  case StateOutOfRange(error: xyz.kd5ujc.scarab.ledger.ChainError)

  /** The node reaches no verdict on a Conway block its era rules apply, for a state or a store of
    * its own (`ChainError.ConwayBlock`, [[BlockNoVerdict.ofConway]]).
    */
  case ConwayRules(cause: xyz.kd5ujc.scarab.ledger.ConwayBlockDefect)

  /** The node reaches no verdict on an Alonzo or Babbage block its era rules apply, for a state or
    * a store of its own (`ChainError.AlonzoBlock`, [[BlockNoVerdict.ofAlonzo]]).
    */
  case AlonzoRules(cause: xyz.kd5ujc.scarab.ledger.AlonzoBlockDefect)

  /** The node reaches no verdict on a Shelley, Allegra or Mary block its era rules apply, for a
    * state or a store of its own (`ChainError.ShelleyBlock`, [[BlockNoVerdict.ofShelley]]).
    */
  case ShelleyRules(cause: xyz.kd5ujc.scarab.ledger.ShelleyBlockDefect)

  /** The rules threw while they judged the block. */
  case Defect(cause: Throwable)

  /** The evaluator's failure as a refusal would carry it. */
  def message: String = this match
    case Evaluation(point, unavailable) =>
      val error = xyz.kd5ujc.scarab.ledger
        .ValidationError(point, xyz.kd5ujc.scarab.ledger.BlockFailure.Tx(unavailable))
      s"evaluation unavailable: ${error.message}"
    case ScriptUnavailable(cause) => s"evaluation unavailable: ${cause.reason}"
    case Projection(cause) => xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect.Projection(cause).message
    case Verification(defect)   => s"verification failed: ${defect.message}"
    case StateOutOfRange(error) => error.message
    case ConwayRules(cause)     => cause.message
    case AlonzoRules(cause)     => cause.message
    case ShelleyRules(cause)    => cause.message
    case Defect(cause)          => s"the rules threw: $cause"

  /** Whether the cause can pass on its own, so that the block is judged again (issue 693). A total
    * match with no default, so a new cause must be placed here.
    */
  def recovery: BlockNoVerdict.Recovery =
    import BlockNoVerdict.Recovery.{Deterministic, Passing}
    this match
      case Evaluation(_, unavailable) => BlockNoVerdict.recoveryOf(unavailable.reason)
      case ScriptUnavailable(cause)   => BlockNoVerdict.recoveryOf(cause.reason)
      // the same build reads the same bytes again
      case Projection(_)   => Deterministic
      case Verification(_) => Passing
      // a quantity of the state stays out of range for the same state
      case StateOutOfRange(_) => Deterministic
      case ConwayRules(cause) =>
        import xyz.kd5ujc.scarab.ledger.ConwayBlockDefect as C
        cause match
          case C.Unavailable(unavailable) => BlockNoVerdict.recoveryOf(unavailable.reason)
          // the same build reads the same bytes and the same state again
          case C.Projection(_) | C.Params(_) | C.UtxoState(_) | C.Gov(_) | C.ProposalsRead(_) =>
            Deterministic
      case AlonzoRules(cause) =>
        import xyz.kd5ujc.scarab.ledger.AlonzoBlockDefect as A
        cause match
          case A.Unavailable(unavailable) => BlockNoVerdict.recoveryOf(unavailable.reason)
          // the same build reads the same bytes and the same state again
          case A.Projection(_) | A.Params(_) | A.UtxoState(_) | A.GovStateRead(_) => Deterministic
      // the same build reads the same bytes and the same state again
      case ShelleyRules(_) => Deterministic
      case Defect(_)       => Passing

object BlockNoVerdict:
  /** The no verdict a Dijkstra block's defect is, where the follower withholds the block for it: a
    * limit of this build that valid peer input can meet. None where the node stops for it. A total
    * match with no default, so a new defect must be placed here.
    */
  def ofDijkstra(defect: xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect): Option[BlockNoVerdict] =
    import xyz.kd5ujc.scarab.ledger.DijkstraBlockDefect as D
    defect match
      case D.Unavailable(cause) => Some(ScriptUnavailable(cause))
      case D.Projection(cause)  => Some(Projection(cause))
      case D.Closure(_) | D.Certification(_) | D.Header(_) | D.View(_) | D.UtxoState(_) |
          D.Gov(_) =>
        None

  /** The no verdict a Conway block's defect is (#85): every one, as the follower withholds the
    * block for each and never stops for one (issue 567); a script the evaluator gives no verdict
    * for and the node's readings that disagree as for a Dijkstra block. A total match with no
    * default, so a new defect must be placed here.
    */
  def ofConway(defect: xyz.kd5ujc.scarab.ledger.ConwayBlockDefect): BlockNoVerdict =
    import xyz.kd5ujc.scarab.ledger.ConwayBlockDefect as C
    defect match
      case C.Unavailable(cause) => ScriptUnavailable(cause)
      case C.Projection(cause)  => Projection(cause)
      case C.Params(_) | C.UtxoState(_) | C.Gov(_) | C.ProposalsRead(_) =>
        ConwayRules(defect)

  /** The no verdict an Alonzo or Babbage block's defect is (#85), as [[ofConway]] for a Conway
    * block's: every one, as the follower withholds the block for each and never stops for one
    * (issue 567). A total match with no default, so a new defect must be placed here.
    */
  def ofAlonzo(defect: xyz.kd5ujc.scarab.ledger.AlonzoBlockDefect): BlockNoVerdict =
    import xyz.kd5ujc.scarab.ledger.AlonzoBlockDefect as A
    defect match
      case A.Unavailable(cause)                             => ScriptUnavailable(cause)
      case A.Projection(cause)                              => Projection(cause)
      case A.Params(_) | A.UtxoState(_) | A.GovStateRead(_) => AlonzoRules(defect)

  /** The no verdict a Shelley, Allegra or Mary block's defect is (#85), as [[ofAlonzo]] for an
    * Alonzo or Babbage block's: every one, as the follower withholds the block for each and never
    * stops for one (issue 567); the node's readings that disagree as for the other eras. A total
    * match with no default, so a new defect must be placed here.
    */
  def ofShelley(defect: xyz.kd5ujc.scarab.ledger.ShelleyBlockDefect): BlockNoVerdict =
    import xyz.kd5ujc.scarab.ledger.ShelleyBlockDefect as S
    defect match
      case S.Projection(cause) => Projection(cause)
      case S.Params(_) | S.UtxoState(_) | S.GovStateRead(_) | S.PoolParamsLayout(_) =>
        ShelleyRules(defect)

  /** Whether an evaluator's missing verdict can pass on its own, by its cause. */
  private def recoveryOf(
      unsupported: xyz.kd5ujc.scarab.plutus.EvalFailure.Unsupported
  ): BlockNoVerdict.Recovery =
    import BlockNoVerdict.Recovery.{Deterministic, Passing}
    import xyz.kd5ujc.scarab.plutus.BackendFailure
    unsupported.reason match
      // a Throwable that reached the evaluator's adapter (an OutOfMemoryError, a linkage
      // error), cooperative interruption, or an unavailable native library: the environment
      case BackendFailure.Defect(_) | BackendFailure.Interrupted |
          BackendFailure.NativeCryptoUnavailable(_) =>
        Passing
      // the same script exhausts the stack again, a budget beyond 64 bits stays so, and an
      // unsupported release, cost model or builtin stays so until a restart
      case BackendFailure.StackExhausted | BackendFailure.BudgetOutOfRange(_) |
          BackendFailure.ReleaseUnsupported(_, _) | BackendFailure.CostModelInvalid(_) |
          BackendFailure.BuiltinUnavailable(_) =>
        Deterministic
      case BackendFailure.Uplc(reason) =>
        import xyz.kd5ujc.scarab.uplc.ledger.Unavailability
        import xyz.kd5ujc.scarab.uplc.builtin.extended.LibraryDefect
        reason match
          // an exception inside the own evaluator, or a builtin's library that threw: the
          // environment
          case Unavailability.Thrown(_) |
              Unavailability.BuiltinDefect(_, LibraryDefect.Thrown(_)) =>
            Passing
          // an evaluation stopped because its thread was interrupted: the rules of a block
          // evaluate with an evaluator that never stops (`PlutusBackend.evaluator`), so only
          // an interruption from outside, the environment
          case Unavailability.Interrupted => Passing
          // a library that answered what it cannot (an input it refuses, a hashed point
          // outside the group, a Miller-loop result without the library's value): the same
          // input and build answer the same
          case Unavailability.BuiltinDefect(
                _,
                LibraryDefect.UnexpectedInput(_) | LibraryDefect.HashedOutsideGroup(_) |
                LibraryDefect.DetachedMlResult
              ) =>
            Deterministic
          // a cost model, machine, denotation or arity this build lacks: the same until a
          // restart
          case Unavailability.CostModel(_) | Unavailability.NoMachine(_, _) |
              Unavailability.NoDenotation(_, _) | Unavailability.BuiltinArity(_, _, _) =>
            Deterministic
          // an evaluation context of another plutus release than the backend's: the node's
          // backend makes its contexts for its own release, so the same build answers the same
          case Unavailability.ReleaseMismatch(_, _) => Deterministic

  /** Whether a cause of no verdict can pass on its own. */
  enum Recovery:
    /** It may pass (memory pressure, a rejected task, a provider's failure): the block is judged
      * again on a capped schedule.
      */
    case Passing

    /** The same build and state answer the same: the block is judged once, until a restart. */
    case Deterministic

/** When a block without a verdict is judged again (issue 693). */
enum NoVerdictRetry:
  /** Not in this run: the cause does not pass on its own, or the block is our own. */
  case Never

  /** After `delay` from the end of the attempt. */
  case After(delay: scala.concurrent.duration.FiniteDuration)

/** Observable follower milestones. */
enum FollowerEvent:
  case Connected(intersection: ChainSync.Point)

  /** `block` was added to our chain. `peerTip` is the tip a peer announced most recently, with the
    * last ChainSync reply of any session, when one has.
    */
  case Extended(block: BlockRef, epoch: BigInt, peerTip: Option[ChainSync.Tip], era: Era)
  case RolledBack(from: ChainSync.Point, to: ChainSync.Point, depth: Int)

  /** Chain selection extended our chain, whose tip is now `tip` (`AddedToCurrentChain` of the
    * reference's ChainDB). One event for a change of the chain, however many blocks it added, where
    * [[Extended]] is one per block.
    */
  case AddedToCurrentChain(tip: ChainSync.Point, view: SelectView)

  /** Chain selection replaced our chain, whose tip was `ours`, by a fork it prefers for `reason`;
    * the fork's tip `tip` is now our chain's (`SwitchedToAFork`). `reason` is none where the fork
    * was adopted on other grounds than the order of the two tips, as a Genesis choice among the
    * candidates is.
    */
  case SwitchedToAFork(
      tip: ChainSync.Point,
      view: SelectView,
      ours: SelectView,
      reason: Option[ChainSelection.ReasonForSwitch]
  )

  /** The rules applied `block`, of a candidate chain selection validates, with the totals of the
    * transactions applied through it: its own and those of the endorser block it certifies
    * (`AppliedBlockTotals`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:730-733`). Only of the Leios build.
    */
  case AppliedBlockTotals(block: ChainSync.Point, totals: TxsTotals)
  case EpochEntered(epoch: BigInt, first: BlockRef)
  case Immutable(block: BlockRef)
  case Reconnecting(reason: PeerError, attempt: Int)

  /** Attempt `attempt` on `block` ended without a verdict: the node's own implementation could not
    * judge it. The block is neither adopted nor recorded as invalid, nobody is blamed, and the node
    * goes on (issue 567); `retry` says when it is judged again (issue 693).
    */
  case NoVerdict(block: ChainSync.Point, cause: BlockNoVerdict, attempt: Int, retry: NoVerdictRetry)

  /** The node judges again `block`, which it had no verdict on: attempt `attempt` (issue 693). */
  case NoVerdictRetried(block: ChainSync.Point, attempt: Int)

  /** The first block of a new era was applied (`from` is empty for the chain's first era). */
  case EraEntered(from: Option[Era], to: Era, first: BlockRef, epoch: BigInt)

  /** An epoch of Shelley-based headers is complete: how each one's leadership was established. */
  case EpochValidated(
      epoch: BigInt,
      era: Era,
      threshold: Long,
      overlay: Long,
      unchecked: Long
  )

  /** A Byron epoch is complete: its boundary and main blocks (every main block is fully validated),
    * how many of them were made by a genesis key other than the round-robin one for their slot, and
    * the transactions they carried.
    */
  case ByronEpochValidated(
      epoch: BigInt,
      boundary: Long,
      verified: Long,
      offSchedule: Long,
      txs: Long
  )

  /** The full ledger entered `epoch`: sizes, pots, protocol version and the running count of
    * transactions whose Plutus scripts were evaluated (phase 2).
    */
  case LedgerEpoch(
      epoch: BigInt,
      utxo: Int,
      accounts: Int,
      pools: Int,
      treasury: BigInt,
      reserves: BigInt,
      protocolVersion: (BigInt, BigInt),
      plutus: xyz.kd5ujc.scarab.ledger.PlutusStats
  )

trait FollowerEvents[F[_]]:
  def emit(event: FollowerEvent): F[Unit]
