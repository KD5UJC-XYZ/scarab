<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger engine: Scarab's transaction rules outside the node

**Status**: Built 2026-12-24 as the module `ledger-engine`, after two rounds of independent review of the design; what
the build changed is in [section 8](#8-as-built). It covers Shelley to Conway; Byron and Dijkstra are planned
([section 9](#9-the-remaining-eras)). **No persisted format changes** ([FMT-1](../design-rules.md#fmt-1)).

Pins: cardano-ledger f649f975 and ouroboros-consensus 82ecba32, as the code it wraps cites them.

## 1. Purpose

Other programs on the JVM (an emulator, a layer 2's tests, a transaction simulator) need the ledger's verdict on a
transaction without running a node. The rules are already pure functions in `ledger`; what is missing is a small
surface that takes a transaction's bytes and a state and returns a typed verdict. The module `ledger-engine` is that
surface. It adds no rule and changes no verdict.

Not in this stage: fetching outputs lazily, reports of script runs, the reference's report names, ticking and epoch
boundaries, Byron, Dijkstra, Scala.js, publishing, and adapters for other libraries. The node does not use the module;
the reader they share is in `ledger` (section 3).

## 2. Surface

A sketch; names may change, the distinctions may not.

```scala
/** Opaque: a whole ledger state at one slot, with everything the rules read there. */
final class Session private[engine] (...):
  def era: Era
  def slot: SlotNo

object Session:
  /** `state` is whole and already ticked to `slot`. */
  def at[E <: EraTag](era: EngineEra[E], state: NewEpochState[E], slot: SlotNo, context: LedgerContext)
      : Either[SessionError, Session]

object LedgerEngine:
  /** A client's submission: the era's local mempool judgment, with its own epoch and index. */
  def submit(session: Session, tx: Bytes): Either[NoVerdict, TxVerdict]

  /** A block's transaction at `index`: LEDGER, as LEDGERS runs it. */
  def inBlock(session: Session, tx: Bytes, index: TxIx): Either[NoVerdict, TxVerdict]

enum TxVerdict:
  case Accepted(next: Session, phase2Valid: IsPhase2Valid)
  case Refused(failures: Failures)                    // typed, never empty, in the rule's order
  case Malformed(problem: TransactionDecodeProblem)   // the reference's decoder refuses the bytes too

enum NoVerdict:
  case Unreadable(cause: ReaderLimit)                 // a limit of this build's reader, not of the format
  case Projection(id: Option[Bytes], cause: EraTxError)
  case Incomplete(cause: IncompleteContext)           // the era history or clock lacks what a rule asked
  case Defect(cause: RuleDefect)
  case Thrown(cause: Throwable)
```

**A session is one point.** It is made from a whole `NewEpochState`, so the parameters, pots, accounts and outputs
cannot come from different points. `at` refuses a slot whose epoch is not the state's, and an era history that does not
cover the slot. The epoch is the session's: a caller cannot pass another. A verdict at a later slot needs a state ticked
to it, which this stage does not do.

Before Conway, `at` also refuses an epoch geometry whose doubled stability window does not fit in 64 bits. The reference wraps there and
Scarab computes exactly, so PPUP's `PPUpdateWrongEpoch` could be a refusal the reference does not give.

**What `at` cannot check** is that the outputs are the whole set, or that no account was left out: an omitted account
looks like an unregistered one. Nor can it tell a history cut short from the reference's own forecast horizon at the
session's point, and a script transaction with a later bound is refused at either, except in Alonzo, which extends the
history linearly from the slot (`unsafeLinearExtendEpochInfo`, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:87` at
f649f975). Both are the caller's obligations,
stated on the constructor: a whole state, and the reference's forecast at that point. The type is
`NewEpochState` and not `LedgerState` because the first is what a snapshot gives.

**Two entry points, not a flag**, since they need different input. A block's transaction needs its index, which a
Shelley registration stores in its pointer; a submission has none, and uses the reference's (no epoch, index 0). For
Conway, `submit` is MEMPOOL and `inBlock` is LEDGER. From Shelley to Babbage both run LEDGER, on those different
environments. `submit` is the ledger's judgment only: the node also measures a transaction first, and for a peer's
transaction may correct the validity flag. So a Conway transaction flagged `isValid = false` whose reference scripts are
over the limit is accepted here and refused by the node: LEDGER checks that limit only when the flag is true
(`Conway/Rules/Ledger.hs:361-365` at f649f975).

**`Refused` means the reference refuses.** The rules' failure channel does not promise that by itself, so outcomes are
mapped by typed cause, in one total match: a missing era history or clock sample that Alonzo's UTXOS records inside
`CollectErrors` is `Incomplete`; a decoder that ran out of stack is `Unreadable`, not `Malformed`; an evaluator that is
unavailable is `Defect`; and `LedgerFailure.Undecodable`, which arrives as a defect but is the transaction's fault, is
placed by whose bytes did not decode. The same holds inside `CollectErrors`: a stored datum that does not read, which
Babbage's script context reports as `AlonzoContextError.Undecodable`, is this build's defect and no verdict.

`Accepted` with an invalid phase 2 is a transaction flagged `isValid = false` whose script fails: it pays its
collateral. Input is the transaction's own CBOR, not the node-to-client wrapper; its body's original bytes are hashed
([BYT-1](../design-rules.md#byt-1)).

## 3. Reading a transaction: one reader

`MempoolState.read` in `node` composes parts that already live in `ledger`: `DetachedRecords.mayHold`,
`DetachedRecords.read` and the era's `fromEnvelopeNode`. A second composition could accept different bytes, so that
composition alone moves into a new file of `ledger`, in a commit of its own that changes no behaviour. It keeps
`StateLayout.of(build)`, the era's lowest decoder version, `Cbor.Limits.Unbounded`, the era's shape, the era reader
inside `DetachedRecords.read`'s retry, and the body's bytes and id when a projection fails. The mapping to the node's
rejections, the catch of exceptions and the Byron, Dijkstra and wrong-era branches stay in `node`.

The file calls definitions `scripts/check_storage_format.py` pins (`StateLayout.of`, `Cbor`, `enum Era`) and moves or
edits none. `RelayedTransactions` uses the same era readers with a fallback of its own, and is not changed.

`LedgerRulesEra.ledger`, a small judgment in `tools` over `ledger`'s LEDGER, moves into `ledger` with its instances, and
`tools` calls it there.

## 4. Deferred, with what each needs first

- **Fetching outputs lazily.** The source must be fixed to the session's point and carried to its successors: a source
  at another point turns a spent output into a wrong verdict. The state after must be compared once merged over the
  same base, because a partial session's totals and stake are not the whole set's.
- **Script reports.** To be recorded where the evaluator is called, in order. Finding the scripts afterwards
  (`EraPhase2.locate`) matches requests and cannot prove which one ran.
- **The reference's names.** Derived from the typed failure when wanted; they stay in `tools`.

## 5. Decisions

| Decision | Chosen | Rejected, and why |
|---|---|---|
| Effects | Pure functions | An abstract `F`: nothing here has an effect once fetching is deferred |
| Fixture readers | Test dependency on `tools` | Copies, which drift |
| `LedgerRulesRun` | Stays in `tools` | Moving it now would make `tools` and this module depend on each other |

## 6. Acceptance

| Check | Expected |
|---|---|
| Dugite Conway LEDGER vectors through `inBlock`, from the original transaction bytes | What the existing suite expects: 932 cases, 930 decoded, 839 accepted with the recorded state after, 91 refused |
| Amaru ledger-rules corpus, all 368 cases, `inBlock` on the case's own epoch and index | `LedgerRulesRun`'s verdict; where it re-judges by LEDGER, an acceptance is `Accepted` |
| `submit` on the same cases | What `ConwayMempoolRun.applyTx` gives under `mkMempoolEnv`, with every failure |
| Reader, through the node's and the engine's entry | The same result on detached records, trailing bytes, a projection failure and the three-field envelope |
| A Shelley registration at an index above 0 | The pointer holds that index |
| `isValid = false`, accepted | With collateral disjoint from the other inputs and a declared return: spending and reference inputs remain, collateral is spent, the return exists |
| A slot in another epoch or outside the history, a doubled window past 64 bits, an unreadable stored datum, an unavailable evaluator, exhausted stack | No session or no verdict, never a refusal |
| Class path | No `node`, `storage`, `consensus` or `network` class on the compile and runtime class paths, by a check shown to fail on a planted dependency |

- **What these do not show.** Every Dugite environment has index 0, and its refusals record no failure names. The Amaru
  comparison is between two callers of the same rules, so it is a regression check, not evidence against the reference.
- The Amaru corpus is not tracked. The acceptance run must have all 368; a run without the corpus reports the test as
  skipped, and that CI does not run it is a gap to record.

## 7. What an outside user still lacks

- **A way to get a state.** The snapshot reader is in `storage` and the fixture builder in `tools`. This is the largest
  gap, and the next stage's first question.
- **Published artifacts**, for this module and the six under it.
- **A stable API**: failures and session inputs are `ledger`'s own types.
- **Two JVM flags** until [#1521](https://github.com/KD5UJC-XYZ/scarab/issues/1521) is resolved.

## 8. As built

- `Session.at` also refuses:
  - a history that places the slot in another epoch than the geometry does, an epoch of no slots, and a history or state
    of another reference build's layout;
  - a history that starts the next epoch at another slot than the geometry does, by the parameters of the slot's era;
  - a slot in the geometry's Byron prefix, and a history whose bounds contradict its parameters or one another
    (`invariantSummary`, ouroboros-consensus 82ecba32 `HardFork/History/Summary.hs:451-498`). An era that ends where it
    starts is taken: the reference's history has one for each era a chain skips;
  - a state whose set of outputs counts more than it holds in memory, the rest being in a backing store;
  - a history with a bound whose slot or epoch is negative or does not fit in 64 bits. The reference's wraps (`mkUpperBound`,
    ouroboros-consensus 82ecba32 `HardFork/History/Summary.hs:125-150`) and `Horizon` computes it exactly, so the two
    would end the forecast at different slots. A bound's time is a `NominalDiffTime`, which has no such limit;
  - before Conway, a state whose next epoch's first slot does not fit in 64 bits. The reference's wraps
    (`fixedEpochInfoFirst`, cardano-base c1e1ed8d `cardano-slotting/src/Cardano/Slotting/EpochInfo/Impl.hs:37-39`) and
    Scarab's PPUP computes it exactly, so the two would take an update for different epochs. Conway has no PPUP, so
    neither this nor the bound on twice the stability window applies to it;
  - a state in the Leios layout whose recorded last tick is another slot. The release layouts record none, so there the
    tick stays the caller's obligation.
- **The context derives the Plutus evaluator and decoder from the reference build** (`LedgerContext.of`), and no caller
  gives them. The builds link different plutus releases, and at protocol version 10 the one of 11.1 decodes a script that
  the one of Leios refuses.
- **The boundary is Scala's.** The constructors of a context and a session are private to the package, and a suite outside
  it shows that Scala code outside `ledger.engine` and its subpackages cannot reach them. Code that declares itself in
  one of those can. Scala compiles such members as public ones of the JVM, so a Java program could still call them; the
  module offers no Java API and promises nothing to one that does.
- A library that does not load during a judgment is `Thrown`, as an exception is.
- `Malformed` holds a `MalformedTx`: `Undecodable` with the reader's problem, or `Inadmissible` with the id and the
  defect a rule found in the transaction's own bytes. A Dijkstra form no reader has yet is `Unreadable`, and so is a list of
  detached records of the reader's own that does not fit the bytes.
- **Two Amaru cases differ from `LedgerRulesRun` in the failure they name.** One's input is not in the
  outputs and the other has no input, so MEMPOOL ends at `AllInputsSpent` before LEDGER; `inBlock` runs LEDGER alone,
  which names the missing input and the empty set. Both refuse.
- **The order of a refusal's failures depends on the build and, on 11.1 and 11.2, on the rule the reference starts
  from.** With `F` LEDGER's own list, which is `inBlock`'s, for the same failures:

  | Root | 11.1 and 11.2 | Leios |
  |---|---|---|
  | LEDGER, which is `submit` before Conway | `F` | `F` |
  | MEMPOOL, which is `submit` in Conway | `F` reversed | `F` |
  | LEDGERS | `F` reversed | `F` |
  | BBODY, a real block | `F`, and the transactions' lists in the block's order | `F` |

  - On 11.1 and 11.2 a rule puts each failure of a rule under it in front of its own list, one at a time, which reverses
    that list at every level (`libs/small-steps/src/Control/State/Transition/Extended.hs:721` at cardano-ledger f649f975,
    `:733` at 29a7d656). On Leios it appends them (`:738` at 8261c3ff). Each returns the root's list as it is.
  - What runs under what is the same in the three: `submit` runs LEDGER for Shelley to Babbage and MEMPOOL for Conway
    (`eras/conway/impl/src/Cardano/Ledger/Conway.hs:57` at f649f975 and 8261c3ff, `:55` at 29a7d656), MEMPOOL and LEDGERS
    run LEDGER, and BBODY runs LEDGERS. Conway's LEDGERS is Babbage's on 11.1 and 11.2 and its own on Leios
    (`eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledgers.hs`).
  - Conway's LEDGERS on Leios skips the transactions after the first refused one (`:216` of that file at 8261c3ff), so a
    block's list has one transaction's failures there.

  So `inBlock`'s order is a refused block's on every build. The **set** can still differ: MEMPOOL, BBODY and, on Leios,
  LEDGERS have failures of their own, and a check that runs only while nothing has failed is skipped after a failure
  outside LEDGER, or of an earlier transaction. This is read from the source. The tests show only `inBlock`'s list as the
  reverse of `submit`'s on 11.1, on the 19 Amaru cases with more than one failure.
- Two `Refused` values with a script's machine error are equal only where they share the evaluator's result: the error
  carries its term unread, which has no equality.
- No transaction was found whose bytes reach `Projection`, `Incomplete` or a reader's stack limit, so those three are
  tested on the outcome mapping itself. The reader has one implementation for both entries, so a projection failure has no
  comparison of its own through the node's.
- The class path check admits Scarab's classes only from the class directories of `codec`, `crypto`, `protocol`, `uplc`,
  `plutus`, `ledger` and the module itself. Any other directory or jar that holds a class file of a package under
  `xyz.kd5ujc.scarab`, one for a single version of Java included, is refused, whatever its name or place, so `tools`, which the module's tests use, is refused too.

## 9. The remaining eras

**The goal is every era, Byron to Dijkstra** ([#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974)). Shelley to Conway is
the first stage, not the end. Proposed 2026-12-29, not implemented:

- **Byron.** `ByronLedger.applyTx` judges a payment against the configuration, the adopted parameters and the outputs, so
  Byron gets a session of its own over a `ByronLedgerState`, which has no `NewEpochState`, and a reader for its own format.
  A failed crypto provider is no verdict. Byron's mempool takes four payloads: payments, delegation certificates, update
  proposals and votes (`Byron/Ledger/Mempool.hs`). Payments come first; the other three get a verdict of their own or an
  explicit "not covered yet", never a refusal. The recorded mainnet blocks have payments; preprod's have only proposals
  and votes.
- **Dijkstra.** The rules and the readers are in `ledger`, and the node's pool runs them for the Leios build. The engine
  takes them for that build, and for 12.0 once the node follows its rules. Forms no reader has yet stay without a
  verdict, never a refusal. The format still changes upstream, so this era follows the node's pin.

Byron comes first: its rules no longer change. Each era lands beside the same era of
[`consensus-engine`](consensus-engine.md#6-the-later-eras). A session stays one point: applying a block's body, ticking
between blocks and carrying Byron's outputs over the handover to Shelley are the caller's until they are built. Each needs evidence from recorded reference blocks before it
is called covered.
