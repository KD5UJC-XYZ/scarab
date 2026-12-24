<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger engine: Scarab's transaction rules outside the node

**Status**: Proposal 2026-12-24; not implemented. It goes to independent review before any code. **No persisted format
changes** ([FMT-1](../design-rules.md#fmt-1)).

Pins: cardano-ledger f649f975 and ouroboros-consensus 82ecba32, as the code it wraps cites them.

## 1. Purpose

Other programs on the JVM (an emulator, a layer 2's tests, a transaction simulator) need the ledger's verdict on a
transaction without running a node. The rules are already pure functions in `ledger`; what is missing is a small
surface that takes a transaction's bytes and a state and returns a typed verdict. The module `ledger-engine` is that
surface. It adds no rule and changes no verdict.

Not in scope: ticking and epoch boundaries, Byron, Dijkstra, Scala.js, publishing, a service, and adapters for other
libraries. The node does not use the module.

## 2. Surface

A sketch; names may change in review, the distinctions may not.

```scala
/** Opaque: an era-typed ledger state, its parameters in force and the context the rules read. */
final class Session private[engine] (...):
  def era: Era

object Session:
  def conway(state: LedgerState[Conway], context: LedgerContext): Either[SessionError, Session]
  def earlier[E <: EraTag](era: LedgerMempoolEra[E], state: LedgerState[E], context: LedgerContext)
      : Either[SessionError, Session]

/** Whose question it is: a client's submission (MEMPOOL) or a block's transaction (LEDGER). */
enum Judging { case Mempool, Block }

/** Keys missing from a `Right` are absent from the set. A `Left` never means absent. */
trait UtxoSource[F[_], +Err]:
  def fetch(inputs: NonEmptySet[TxIn]): F[Either[Err, Map[TxIn, TxOut]]]

object LedgerEngine:
  def applyTx[F[_]: Monad, Err](source: UtxoSource[F, Err])(
      session: Session, tx: Bytes, env: SlotEnv, judging: Judging
  ): F[Either[NoVerdict[Err], TxVerdict]]

enum TxVerdict:
  case Accepted(next: Session, phase2Valid: IsPhase2Valid, scripts: Vector[ScriptRun])
  case Refused(failures: Failures, names: NonEmptyVector[ReferenceName])
  case Malformed(problem: TransactionDecodeProblem)

enum NoVerdict[+Err]:
  case Source(cause: Err)
  case Projection(id: Option[Bytes], cause: EraTxError)
  case ConwayDefect(cause: ConwayRuleDefect)
  case EarlierDefect(cause: LedgerMempoolDefect)
  case Thrown(cause: Throwable)
```

- **Three verdicts.** `Refused` is a rule's failure, typed and in the reference's order; `Malformed` is bytes the
  reference's decoder refuses too. `NoVerdict` is this build's own inability to judge and is never a refusal.
- **`Accepted` says whether phase 2 was valid**: a transaction with `isValid = false` whose script fails is accepted
  and pays its collateral.
- **Input** is the transaction's own CBOR, whose original bytes are hashed ([BYT-1](../design-rules.md#byt-1)), not the
  node-to-client wrapper.
- **A function, not a trait**, for the engine: there is one implementation.
- `SlotEnv` holds the slot, with the epoch and the transaction index optional: the node's mempool gives LEDGER no epoch
  and the index 0, while the recorded cases state both.

## 3. Reading a transaction: one reader

`MempoolState.read` in `node` composes parts that already live in `ledger`: `DetachedRecords.mayHold`,
`DetachedRecords.read` and the era's `fromEnvelopeNode`. A second composition could accept different bytes, so that
composition alone moves into a new file of `ledger`, in a commit of its own that changes no behaviour. The mapping to
the node's rejections, the catch of exceptions and the Byron, Dijkstra and wrong-era branches stay in `node`.

The file calls definitions `scripts/check_storage_format.py` pins (`StateLayout.of`, `Cbor`, `enum Era`) and moves or
edits none. `RelayedTransactions`, which reads through the same era readers on its own, is not changed.

## 4. The unspent outputs a session does not hold

1. Decode. Malformed bytes never reach the source.
2. Take the body's spending, collateral and reference inputs, and `utxo.missing` of them. If none is missing, the
   source is not called.
3. Fetch once, keep only the keys asked for, and add them with `utxo.withResident`.
4. Run the pure rules.

A failed fetch is `NoVerdict.Source` and leaves the session as it was. A spent input is a deletion in the session's
changes, so it is not missing and a double spend is refused without a second read.

A lazy session's totals (`coin`, `count`, `stake`, `ptrStake`) are not those of the whole set, which is why no epoch
boundary is offered. Accounts, pools, DReps, committee, proposals and pots must be complete in the session.

## 5. Script units

The verdict lists each script run with its redeemer, its declared units and its result. The scripts are found by
`EraPhase2.locate`, and the rules are given an evaluator that answers from lazy results kept once, so a script runs at
most once and only when the rules reach it. A refusal lists none in this stage: reporting them would run scripts the
rules had not reached.

## 6. Decisions

| Decision | Chosen | Rejected, and why |
|---|---|---|
| Rule applied | Both, by `Judging` | MEMPOOL only: the recorded LEDGER cases could not be held to their results, and a layer 2 asks the block's question |
| Source failures | `Either` with the caller's type | `Raise`: a failure could bypass `NoVerdict` |
| Fixture readers | Test dependency on `tools` | Copies, which drift |
| `LedgerRulesRun` | Stays | Moving it now would make `tools` and this module depend on each other |

`Judging.Block` for Conway is `LedgerRulesEra.ledger`, a small judgment in `tools` over `ledger`'s own LEDGER rule. That
function and its instances move into `ledger`, and `tools` calls them there; CERTS alone stays in `tools`. For Shelley to
Babbage the mempool applies LEDGER itself, so both cases judge alike.

## 7. Acceptance

| Check | Expected |
|---|---|
| Dugite Conway LEDGER vectors, `Judging.Block` | What the existing suite expects: 932 cases, 930 decoded, 839 accepted with the recorded state after, 91 refused |
| Amaru ledger-rules corpus, 368 cases | Case by case the outcome of `LedgerRulesRun`, which judges by MEMPOOL and, where only the mempool refuses, by LEDGER |
| The node's transaction decoding suites | Unchanged by the shared reader |
| Lazy source | The same verdict and state after as with the whole set; a failed source gives no verdict; a double spend is refused without a read |
| Class path | No `node`, `storage`, `consensus` or `network` class on the module's compile and runtime class paths, by a check shown to fail on a planted dependency |

The Amaru corpus is not tracked, so its test names a path and reports itself skipped without one. That is a gap to
record when the module lands.

## 8. What an outside user still lacks

- **A way to build a session.** The snapshot reader is in `storage` and the fixture builder in `tools`. This is the
  largest gap, and the next stage's first question.
- **Published artifacts**, for this module and the six under it.
- **A stable API**: failures and session inputs are `ledger`'s own types.
- **Two JVM flags** until [#1521](https://github.com/KD5UJC-XYZ/scarab/issues/1521) is resolved.
