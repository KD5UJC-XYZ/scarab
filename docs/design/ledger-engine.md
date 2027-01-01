<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger engine: Scarab's transaction rules outside the node

**Status**: Built 2026-12-24 as the module `ledger-engine`, after two rounds of independent review of the design; what
the build changed is in [section 8](#8-as-built). It covers every era: Byron ([section 9.1](#91-byron), built 2026-12-31),
Shelley to Conway, and Dijkstra under the builds that enter it ([section 9.2](#92-dijkstra), built 2027-01-01). **No persisted format changes** ([FMT-1](../design-rules.md#fmt-1)).

Pins: cardano-ledger f649f975 and ouroboros-consensus 82ecba32, as the code it wraps cites them.

## 1. Purpose

Other programs on the JVM (an emulator, a layer 2's tests, a transaction simulator) need the ledger's verdict on a
transaction without running a node. The rules are already pure functions in `ledger`; what is missing is a small
surface that takes a transaction's bytes and a state and returns a typed verdict. The module `ledger-engine` is that
surface. It adds no rule and changes no verdict.

Not in the first stage: fetching outputs lazily, reports of script runs, the reference's report names, ticking and epoch
boundaries, Byron and Dijkstra (both since added), Scala.js, publishing, and adapters for other libraries. The node does not use the module;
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
the first stage, not the end.

- **Byron**, built 2026-12-31: all four payloads of its mempool, and a block's payments ([section 9.1](#91-byron)).
- **Dijkstra**, built 2027-01-01: a submission and a block's transaction, under the Leios build and 12.0 ([section 9.2](#92-dijkstra)).

Each era lands beside the same era of
[`consensus-engine`](consensus-engine.md#6-the-later-eras). A session stays one point: applying a block's body, ticking
between blocks and carrying Byron's outputs over the handover to Shelley are the caller's until they are built. Each needs evidence from recorded reference blocks before it
is called covered.

### 9.1 Byron

Paths under `Cardano/Chain` are of `eras/byron/ledger/impl/src` at cardano-ledger f649f975; that directory is the same at the
pins of 11.2, 12.0 and Leios, so no part of this depends on the build.

**Surface.** Types of its own, since Byron has no `NewEpochState`, no index, no phase 2, and one failure where the later
eras list all: each rule stops at its first.

```scala
final class ByronContext                       // the ledger's configuration, with its signature verifier
object ByronContext:
  def of(config: ByronLedger.Config): Either[ByronContextError, ByronContext]

final class ByronSession                       // a ticked `ByronLedgerState`, its slot and context
object ByronSession:
  def at(state: ByronLedgerState, slot: SlotNo, context: ByronContext): Either[ByronSessionError, ByronSession]

object ByronEngine:
  /** A client's submission: `[kind, payload]`, one of the four kinds. */
  def submit(session: ByronSession, payload: Bytes): Either[NoVerdict, ByronVerdict]
  /** A payment of a block, `[transaction, witnesses]`, as the block holds it. */
  def inBlock(session: ByronSession, tx: Bytes): Either[NoVerdict, ByronVerdict]

enum ByronVerdict:
  case Accepted(next: ByronSession, id: Bytes)
  case Refused(id: Bytes, failure: ByronFailure)   // of a Payment, a Certificate, a Proposal or a Vote
  case Malformed(problem: LedgerDecodeError)
```

**The two entries hash different bytes.**

- A submission is not judged on the bytes it came in. `decodeByronGenTx` reads it, encodes the value again and annotates
  it with that encoding (ouroboros-consensus 82ecba32 `Byron/Ledger/Mempool.hs`, `canonicalise`). The payload's id, the
  size the fee and the limit are taken from, and the bytes under each signature are the new encoding's. So a payment
  with one length written wider than needed is accepted if its witnesses sign the canonical transaction, and refused for a
  wrong signature if they sign the bytes sent; the oracle has both.
- A block's payment keeps the block's bytes for its size, its fee and its signatures. Only the outputs it creates are under
  the hash of the transaction encoded again, at addresses encoded again, which is `ByronLedger.applyTx`'s work
  ([#966](https://github.com/KD5UJC-XYZ/scarab/issues/966)).

What is hashed and signed differs by kind too. A payment's id is of the transaction without its witnesses, which sign that id; the
id of the other three is of the whole value, signature included, while the signature covers a part of it.

`ByronCanonical`, in `ledger`, writes these values. It follows each `EncCBOR` instance at decoder version 1, and the result is
not the input with shorter heads:

| Part | Written as |
|---|---|
| A transaction's inputs and outputs | Lists of indefinite length (`encodeList` below version 2) |
| The witnesses, a `Vector` | A list of definite length |
| An input, a witness, the fee policy | `[kind, #6.24(bytes)]`, the bytes being the inner value encoded again |
| Attributes and a proposal's metadata | Maps of definite length, whatever their size; the keys of attributes ascending, those of the metadata in the order of `Text`, which is that of their UTF-8 |
| The value of an attribute the ledger does not interpret | Its bytes, as they came |
| An address | Its own envelope and checksum again, over the attributes it carried (`ByronAddress.canonical`) |
| A proposal's own attributes | The empty map, which is all its decoder takes |
| An installer's hash (`Update/InstallerHash.hs`) | The second hash as given; the other three replaced by the hash of one zero byte |
| A vote's decision (`Update/Vote.hs`) | `true`, whatever was sent |
| The 14 parameters of a proposal | Each a list of none or one |
| The slot duration and the four sizes, each a `Natural` | An integer in its shortest form, a bignum only from 2^64 |
| The fee policy (`Common/TxSizeLinear.hs`) | The summand rounded to whole lovelace, a half to the even one, then both as billionths |

The summand is rounded into a `Word64` before its bound is checked, so 2^64 lovelace is read as 0, while one more than all
lovelace is malformed. The multiplier has a sign and no bound.

**One reader.** `ByronTransport.mempoolPayload` reads a submission as the reference's decoder does, and returns no
value; `ByronTx`, `ByronCert` and `UpdatePayload` return values. `ByronPayload.submitted` composes them: the first
decides, the writer gives the canonical bytes, and the value decoders read those. Only the first makes a `Malformed`. A
value decoder that refuses what it admitted is this build's defect and no verdict. A block's payment is read by the same
two without the writer. The node still answers a Byron submission as it does today.

**The rules each kind runs** (`applyMempoolPayload`, `Byron/API/Mempool.hs`), each against the ticked state:

| Kind | Rule | State it changes |
|---|---|---|
| Payment | `updateUTxO` with the one transaction, under the adopted parameters | The outputs |
| Delegation certificate | `updateDelegation` with the one certificate, which schedules it and ticks the delegation again | The delegation |
| Update proposal | `registerProposal` alone | The update state |
| Vote | `registerVote` alone | The update state |

The last two are not what a block's update payload runs. `registerVotes` goes on to move the software of confirmed
proposals to the application versions, and `registerUpdate` goes on to the endorsement, which drops expired proposals
(`Update/Validation/Interface.hs`). A submitted vote does neither. This is also why `inBlock` takes payments only: a block's
proposal and votes are judged together with the block's own endorsement, which is a rule of the block.

**Sums on machine words.** The reference counts in `Word64`, `Word32` and `Word16`, and some of its sums wrap or stop at the
greatest value. `ByronWords`, in `ledger`, does the same, for the node as well: the script version after 65,535 is 0, the
software version after 2^32 − 1 is 0, `2k` and `4k` wrap, a certificate's activation slot stops at the greatest one, and the
slot from which consensus takes an update to start Shelley wraps. The oracle has the two version steps and the last two
slots; `2k`, `4k` and the start of Shelley are read from the source. No network is near any
of them.

**A session.** `ByronLedgerState` records the slot of its last block and not that it was ticked, so the engine ticks it:
`at` takes the state after a block and applies `ByronLedger.tick`, the reference's `applyChainTick`. The state must not
have been ticked since its block: two ticks can adopt another update than one does and, in the last slot of all, another
delegation. `at` refuses only a slot before the state's last. The same slot is taken: a boundary block shares its slot with the epoch's first main block, and the state does not say which it
ended with.

`ByronContext.of` refuses an epoch of no slots and more than 255 genesis keys: the reference panics on both (`fromSlotNumber`,
`Slotting/EpochAndSlotCount.hs`; `toNumGenKeys`, `Byron/API/Mempool.hs`), so there is no answer to give. It also refuses a protocol magic
outside `Word32` and a `k` outside `Word64`, which the reference cannot hold. The second panic is only
of a proposal, a vote and the end of an epoch; the engine refuses such a genesis for the other payloads too.

Four things are the caller's obligations, stated on the constructor: that the outputs are the whole set, that the state is of the
configuration's chain, that it is as its last block left it (a session's own `state` is not), and that the
slot is before Byron's end. The last needs the next era's start, which the state only implies once an update is stable;
[`consensus-engine`](consensus-engine.md) places the header. The genesis is one its reader gives: the parameters of one
made by hand are not checked. No address is asset-locked, as cardano-node configures its ledger; one
configured otherwise refuses payments from the addresses it locks.

**Outcomes**, in one total match:

- A failed signature provider is no verdict (`ProviderDefect`), nor is a rule or a verifier that throws.
- `ByronError.Decode` is no verdict: the transaction's own addresses were read before the rule ran, so what does not
  decode there is a stored output's, or an address this build wrote wrongly.
- `ByronError.WitnessCount`, which the reference does not have, and the errors only a block raises (its magic, its sizes, its
  proofs, its signer, an endorsement's) are defects if a rule ever returns one here, never a refusal.
- A reader that runs out of stack has not read the payload: `NoVerdict.Unreadable`. Its only other bound is the greatest size of an
  input, so a list or a string said to be longer than that is malformed, as in the reference.
- A fee whose fixed part is over the greatest lovelace has three outcomes, by where it is. In a submitted proposal it is malformed: the
  reference's reader refuses it. In the state's adopted parameters it is the state's defect and no verdict, as the reference reads no such
  parameter; so is a negative size, which no payment has. A sum of the fee that overflows is a refusal.
- Every other error is `Refused`, with the typed cause of the rule.

`submit` is the ledger's judgment only, as in the other eras. The node first measures a submission of any of the four kinds
against the adopted `maxTxSize` (`txMeasurePhase1`, `Byron/Ledger/Mempool.hs`), so it refuses a certificate, a proposal or a
vote over that size where the ledger's rule for it has no such check, and names the size of a payment before any other
fault.

**Evidence.**

| Suite | What it compares |
|---|---|
| `ByronEngineReferenceSuite` | 94 payloads of the four kinds with the unchanged released ledger ([oracle](../../scripts/oracle/byron-mempool-payload/README.md)): canonical bytes, id, verdict, the error's constructor, and the outputs, delegation and update state after (not the tip, which the reference's call does not have). Then 134 payloads with one head written longer: 127 are read, to the same canonical bytes and verdict, and 7 are not. And a block's payment in 47 encodings ([oracle](../../scripts/oracle/byron-block-payment/README.md)), through `inBlock` |
| `ByronEngineRecordedSuite` | Six payments of recorded mainnet blocks, through both entries, on the outputs an explorer reports. Preprod's two proposals and fourteen votes, submitted in order at their slots from its genesis, with the votes and proposals its blocks leave. The recorded bytes are their own canonical encoding |
| `ByronEngineOutcomeSuite` | No session and no verdict: a provider that fails or throws, a stored address that does not decode, an exhausted stack, a slot before the state, a genesis the reference panics on |

**What these do not show.**

- No capture has a submission of any kind to a Byron node, so everything about `submit` that the recorded payloads do not
  reach rests on the oracle. It repeats `canonicalise`, a few lines of ouroboros-consensus, over the ledger's own instances.
- The only certificates in the recorded blocks are those of the genesis, in the headers. Submitted, they are refused, as their epoch is taken;
  the accepted certificates are the oracle's.
- The recorded blocks compare a proposal and a vote with Scarab's own block rule, which is a check of the two paths against each other and
  no evidence about the reference beyond the chain's own acceptance.
- The oracle's states are of one small genesis with `k = 2`. A case that follows another ticks the state that one left, which no
  session does; it compares the rules on that state. The fields inside an error are not compared, except for the kind of lovelace error.
- One recorded mainnet payment is left out, as the outputs it spends are not recorded.
- No payload was found that exhausts the reader's stack; that outcome is tested on the mapping itself (`OutcomeMappingSuite`).

No format changes: the session holds `ByronLedgerState` as it is.

### 9.2 Dijkstra

**Status: reviewed 2026-12-31, built 2027-01-01**; what the build changed is at the end. Pins of the Leios build unless said otherwise: cardano-ledger 8261c3ff and
ouroboros-consensus ee9649b0. Those of 12.0 are ea09ca5b and, for the ledger, one revision per package
([ADR 0001](../adr/0001-haskell-node-as-reference.md)): the Dijkstra package is at 89d02d31, the core package is not. Paths under `Dijkstra/` are of
`eras/dijkstra/impl/src/Cardano/Ledger`. Much of the port in `ledger` cites 9df9f98c; what this section relies on is read again at the build's own pin.

**Surface.** The era is one more `EngineEra`, `InDijkstra`, of the same `Session`, `submit` and `inBlock`: it has a `NewEpochState`, a
phase 2 and a rule that lists its failures. `Failures` gets two cases, as the two entries have different roots:

- `DijkstraMempool`, for `submit`: MEMPOOL's failures. Its transition gives a LEDGER failure it wraps, or its own `AllInputsAreSpent`
  (`Dijkstra/Rules/Mempool.hs:79-122`); the type's third, `MempoolFailure` with a text, comes from no rule;
- `DijkstraLedger`, for `inBlock`: LEDGER's failures bare.

Order and duplicates are kept. The reference can list one failure twice.

**The builds.** Both builds whose node enters Dijkstra are judged, Leios and 12.0, each by its own rules, readers and Plutus release. `Session.at`
refuses 11.1 and 11.2 with a `SessionError` of its own: as Scarab runs them they stop at protocol version 11 (the
reference's can go further with its experimental hard forks switched on, which Scarab does not follow). The two builds differ in verdicts: in
legacy Plutus mode Leios refuses a zero withdrawal from a funded account and 12.0 takes it (`Dijkstra/Rules/Entities.hs:388-409` at
each pin). So evidence of one says nothing of the other, and each is called covered on its own.

**What is read.** Two forms, unlike the earlier eras' one:

| Entry | Form | Reader | Validity flag |
|---|---|---|---|
| `submit` | `[body, witnesses, auxiliary data]`, or four items with a `true` third (`decodeDijkstraTopTxInMempool`, `Dijkstra/Tx.hs`) | `DijkstraTx.fromSubmission` | Valid; `false` is malformed |
| `inBlock` | `[body, witnesses, auxiliary data, flag]` (`decodeDijkstraTopTxInBlock`) | `DijkstraClosure.deserializeTxForLeios`, the whole-byte reader of that form | As written |

A submission whose Plutus scripts are run and fail is refused with `ValidationTagMismatch`, and is never accepted with
`Phase2Invalid`. Where their contexts cannot be made it is refused with `CollectErrors`, and no Plutus script runs. The node tries a
peer's transaction again with the other flag if the mismatch is its only failure; that stays the node's. The id and the witnesses are over the body's bytes as sent.

**What runs.**

| Entry | Rule | Run in `ledger` | Environment |
|---|---|---|---|
| `submit` | MEMPOOL | `DijkstraMempoolRun.mempool` | `mkMempoolEnv`: the slot, no epoch, the least index |
| `inBlock` | LEDGER, one step of LEDGERS | `DijkstraRebuilderRun.ledger` | The slot, the state's epoch, the given index |

Both with every check validated (`ValidateAll`). For one step of LEDGERS (`Conway/Rules/Ledgers.hs:208-234`, `Dijkstra/Rules/Ledger.hs:392-430`):

- the session's state is the one after the transactions before it in the block;
- the annotation and the original outputs LEDGER keeps for the whole batch are read from that one state, once, so that the size
  of the reference scripts, which the run takes from the outputs and the reference from the annotation, cannot differ;
- the script cache is empty, where LEDGERS hands on that of the transaction before. It is looked in for a script the batch provides
  itself, after the batch's own scripts (`Alonzo/UTxO.hs:461-495`), and for those of the auxiliary data, which on a miss are checked
  from the bytes (`Alonzo/TxAuxData.hs:494-512`). So it saves work and decides nothing. The oracle checks that: a LEDGERS of two
  transactions, the first filling the cache, against LEDGER alone on the state the first left;
- the index is passed and Dijkstra's LEDGER does not read it. The block's limits are the fold's and are not judged.

**Scripts of the batch.** The scripts a transaction may use are more than those of the outputs it finds: also those of its outputs
and of its collateral return, and of its sub-transactions' (`Dijkstra/UTxO.hs:205-233, 370-384`), though a valid transaction never
creates its collateral return. The size of the reference scripts counts none of these, only those of the inputs spent and referenced
at each level (`Conway/UTxO.hs:177-187`), read from the state before the batch.

`submit` first asks whether every input of the top level is spent, and if so gives `AllInputsAreSpent` alone. A stored output of a
sub-transaction that this build cannot read must not come before that: the outputs are read into the era after the guard, or the
reading's defect is kept until LEDGER needs it.

The proposals are a state beside the ledger's in both runs. Taking them from the governance state and putting them back is the one step of
`DijkstraState` in `node` that the engine needs; it moves to `ledger` and `node` calls it there. Nothing else moves.

**A session** keeps every check of `Session.at`, among them that of the last tick, which both layouts record. A tick and an epoch that agree do not show
that state, globals and history are of one chain point. So these stay the caller's, stated on the constructor: that the state is whole, with its
parameters and cost models, treasury, accounts, proposals, committee, constitution, pools with their future parameters, and the
indexes of VRF and BLS keys; and that the network, the system start and the forecast are its chain's. The Leios voting committee is read by
the block's rules and by neither entry.

**Outcomes.** A defect of this build must not become a refusal, nor a refusal of the reference no verdict. Three places decide it, each a total match:

1. *The reader.* An `EraTxError.Decode` is `Malformed`, but for what its cause says is this build's: an exhausted stack or a
   reader's bound is `Unreadable`, a failed BLS library is no verdict. The key's reader wraps all of these as `LeiosCertificate` today, so
   the match looks inside. Bytes that are no key are `Malformed`; a key whose proof is wrong is read, and is
   POOL's refusal where POOL runs (`Dijkstra/Rules/Pool.hs:239-247`). It does not run for a block's transaction whose flag is `false`
   (`Dijkstra/Rules/Ledger.hs:432-477`), which may be accepted with such a key, so no reader checks the proof. `NotInEra` stays `Projection`: neither reader makes one, so it would be a defect.
2. *The rules' defects* (`DijkstraRuleDefect`). No verdict, but for the defects of the transaction's own bytes that the
   reference's decoder refuses, as Conway's mapping has them. `Leios` and `EndorserBlock` are the block's; here they are defects.
3. *The failures.* `CollectErrors` can hold what only this build says: a stored datum it does not read, a clock without a sample, also within a
   sub-transaction's context error. The match goes through every level and gives no verdict for those. `CertificateNotSupported` is the
   reference's own in Dijkstra (`Dijkstra/TxInfo.hs:369-383`), unlike in the eras `TranslationOrigin.ofAlonzo` was
   written for, so Dijkstra has its own table.

**A failure's text.** The text of a past-horizon error is inside the encoded failure and prints the era history, its Peras rounds too. `Horizon` holds
them: consensus gives Dijkstra rounds of 90 slots (`Peras/Params.hs:243-245`) and counts those completed at the era's end
(`HardFork/History/Summary.hs:125-154`). The failure of a PlutusV4 script still differs from the reference's in its text, in the node too, which has no
printer for V4's context ([item of #796](https://github.com/KD5UJC-XYZ/scarab/issues/796#issuecomment-8289561715)). The verdict, the failures and their order are the same.

**Not covered:** an endorser block's closure, its certificate and announcement, and Leios votes. Governance votes in a transaction are covered.

**Evidence.** What is recorded is not enough. `fixtures/reference/dijkstra-rules` has each rule on its own, at 9df9f98c, and leaves out LEDGER whole,
Plutus scripts, guards and sub-transactions. The devnet chain has one payment.

1. A new oracle, `dijkstra-mempool`, on the unchanged ledger, built for each build from the packages its node links, each at its own revision;
   the fixture names them. A submission is decoded as `MempoolTx`, as `Tx` alone selects the block's form, and goes to
   `applyTxWithFullValidation`; a block's form goes through LEDGER. Per case: the build, the bytes, the ticked state and the globals it
   starts from, the slot and index, the verdict, the encoded failures in order, and the ledger state after. The cases:
   - payments, every kind of certificate, proposals and votes, at the top level and in sub-transactions;
   - inputs of the top level all spent while a sub-transaction has a live one, with an independent error beside it; inputs partly spent, which gives the same failure twice;
   - a Plutus script of each version that succeeds and one that fails, each under both flags in a block, with the collateral's effects;
   - guards, direct deposits, balance intervals and the zero withdrawal the builds differ on;
   - a script whose only source is the transaction's own output, its own collateral return or a sub-transaction's output; a reference to an
     output that a sub-transaction of the same batch spends; the size of the reference scripts at the limit and one byte over, under both flags;
   - a validity bound past the horizon, at both levels, with a consensus forecast longer than a Peras round, its text compared whole;
   - a key that is no key; one with a wrong proof, in a submission and in a block's transaction under both flags;
   - each decoder refusal of the two forms.
2. The devnet's payment, recorded under w49, judged again at the claimed pin through both entries. The state after is compared before the block's
   own rule records the announcement.
3. The node's pool against the engine at the rule both call, past the pool's measures and before its second try: a check that the two agree, and none about the reference.

Provider failures and this build's limits have no reference case; `ByronEngineOutcomeSuite`'s way is taken for them.

**As built.**

- The oracle has 238 cases on two states, run on the ledgers of both builds ([fixture](../../fixtures/reference/dijkstra-mempool/README.md)).
  `DijkstraEngineReferenceSuite` compares both entries with every one: the kind of the answer, the encoded failures in order, the script flag and the whole state after.
  Two things are left out of the encoded failures: the text of a failed V4 script, of which the cause is compared, and in a past-horizon text the
  hash that cabal gives a package, which differs between any two builds.
- `DijkstraEngineNodeSuite` has the devnet's payment, whose state after is the one its block leaves but for the announcement, and the node's pool on every submission.
  `DijkstraEngineOutcomeSuite` has the outcomes no case reaches.
- The Peras rounds were added to `Horizon` with this, so the node's text has them too. The suite compares the node's own history with the one
  consensus gave the oracle.
- A new Leios pin means recording again, and no stability is promised for this era.

No persisted format changes: the fixtures hold transactions, failures and fields of the state,
and no native snapshot.
