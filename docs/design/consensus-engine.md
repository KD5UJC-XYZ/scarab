<!-- SPDX-License-Identifier: Apache-2.0 -->
# Consensus engine: header rules, forks and rollbacks outside the node

**Status**: Proposal 2026-12-29, revised after two independent reviews. Stage 1 (Shelley to Conway) was built
2026-12-30, after the corrections and the move of section 3; stages 2 and 3 are planned. Level 3: it moves header rules
the node runs. Tracked in [#2024](https://github.com/KD5UJC-XYZ/scarab/issues/2024).
**No persisted format changes** ([FMT-1](../design-rules.md#fmt-1)).

Pins: ouroboros-consensus 82ecba32 and cardano-ledger f649f975 (11.1); the 11.2 build's are 88ae3dbc and 29a7d656, where
the rules cited are the same at other lines. Paths without a package are under
`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/`.

## 1. Purpose

An emulator with forks and rollbacks, a simulator of the protocol or a tool that checks headers needs three answers
without running a node: is this header valid on this chain, which of two chains is preferred, and what is the chain
after a block or a rollback. The rules exist as pure functions, most of them in `consensus`. The module
`consensus-engine` is a small surface over them, as [`ledger-engine`](ledger-engine.md) is over `ledger`. It adds no
rule.

**The goal is every era, Byron to Dijkstra, on one chain that crosses their boundaries.** It is reached in stages, and
the module is not complete before the last:

| Stage | Eras | Builds |
|---|---|---|
| 1 | Shelley to Conway | 11.1, 11.2 |
| 2 | Byron, its boundary blocks and the handover to Shelley | 11.1, 11.2 |
| 3 | Dijkstra: Praos2 headers and the crossing from Conway | Leios; 12.0 once the node follows its rules |

Sections 2 to 5 are stage 1 in detail, with a surface the later stages add to (section 6).

**Not in any of these stages**: block bodies; the wall clock (`InFutureCheck`); ChainSync's and Genesis's policies
(patience, density, the limit on eagerness); choosing among many candidates and falling back when a body is invalid;
Leios votes, announcements and endorser blocks, beyond what a Dijkstra header's own validation reads; Peras; forging;
publishing. The node does not use the module; what they share is in `consensus` (section 3).

## 2. Surface

The surface in outline; [As built](#as-built) says where stage 1 differs from the proposal.

```scala
/** The configuration, each constant held once. */
final class ConsensusContext private[engine] (...)
object ConsensusContext:
  def of(globals: LedgerGlobals, geometry: EpochGeometry, forks: HardForkConfig, rollbackLimit: Int,
      checkpoints: HeaderCheckpoints, verdicts: Verdicts): Either[ContextError, ConsensusContext]

/** The ledger a header is judged from, as far as header rules read it: the state after the block at `tip`. */
enum LedgerAnchor:
  case Shelley[E <: EraTag](tip: Option[BlockRef], ledger: LedgerForecast[E], afterVoting: Word32)

/** A header's own bytes with the form they are in: an era's; in stage 2 also Byron's main and boundary forms. */
final class EncodedHeader private (...)

/** Our chain: an immutable tip that only moves forward, and at most `rollbackLimit` blocks after it. */
final class Selection private (...):
  def forkAt(point: Point): Either[ForkError, Candidate]
  def compare(candidate: Candidate): Either[NotComparable, Preference]
  def intersection(candidate: Candidate): Either[NotComparable, Point]
  def adopt(candidate: Candidate): Either[NotComparable, Adopted]    // the new selection, the newly immutable blocks
object Selection:
  def start(context: ConsensusContext, checkpoint: Checkpoint): Either[StartError, Selection]

/** A chain that forks from a selection: the selection's blocks up to the fork, then its own, none dropped. */
final class Candidate private (...):
  def extend(anchor: LedgerAnchor, header: EncodedHeader): Either[NoVerdict, HeaderVerdict]
  def rollback(point: Point): Either[ForkError, Candidate]

enum HeaderVerdict:
  case Valid(next: Candidate)
  case Refused(error: HeaderRefusal)
  case Malformed(error: ChainError)

enum Preference:
  case Keep
  case Switch(rollbackTo: Point, depth: Int, reason: ReasonForSwitch)
```

**Only `extend` adds a header**, so every header of a candidate has passed the rules from the state its parent left, and
a caller cannot pair a header with another parent's state. Each block keeps its whole header checkpoint: its reference
and the header state after it.

**A selection and a candidate are different things.** Cutting both to the last k blocks would lose the point where they
part. So a candidate keeps the selection's blocks from the immutable tip it was forked at, its fork and every header of
its own, each with its checkpoint; the blocks are shared, not copied. Only adopting trims.

A comparison looks for the newest block the two share **now**, not for the fork point: the selection may since have
adopted part of the candidate, or have left the branch the candidate was forked from. The depth is counted on the
selection's side from that block. The preference is judged on the tips of the two whole chains, not on the parts after that
block: in Byron a boundary block of an equal number wins the tie against the block before it. The reference does the same
where no Peras weight is recorded (the intersection test of `MiniProtocol/ChainSync/Client.hs:963-992`, `Util/AnchoredFragment.hs:186-203, 232-248`). With no
shared block at or after the immutable tip the two are not comparable. A selection holds no more than the limit after its
immutable tip, so no switch can roll back more.

`adopt` does not ask which chain is preferred: the caller decides, after its own check of the bodies. It joins the
selection's blocks up to the shared one with the candidate's after it, moves the immutable tip forward for good, and names
the blocks that became immutable by it. Two chains whose states differ at the newest shared block are not comparable:
joined, they would hold states no one chain has. Their selections were started from checkpoints that disagree, or a shared
header was judged from different ledgers or as of different eras. After a detour that made a block of one branch immutable, the other branch is no
longer comparable. A candidate belongs to the context of its selection; one of another context is not comparable, since
two contexts can hold different header checkpoints.

**The rollback limit is its own input.** It is Byron's k, also on a chain that starts in Shelley (`ChainStoreK` in
`node`), while forecasts and nonces use Shelley's. A devnet can have 2160 and 10.

**The header is given as bytes.** A decoded one could carry another's hash. From Shelley to Conway the hash is over the
bytes received, and the KES signature is over the header body encoded again at its protocol version; the shared rules do
both. The era alone does not name the form: a Byron header is a main or a boundary one.

**The ledger is an anchor, not the tip's**, so a fork can be checked ahead of its bodies. The anchor's block must be one
the candidate keeps, and its reference and era must be those of the checkpoint there. **The verdict is relative to that
ledger.** The reference's ChainSync client forecasts from the newest intersection with its own chain
(`MiniProtocol/ChainSync/Client.hs:1794-1814`); a caller that wants its verdict gives the ledger at `intersection`. A later
ledger of the candidate's own has a later horizon and can answer where the client would wait.

**`extend` judges the header only.** Its order is the reference's: the anchor's place, then the forecast's range, then
the envelope (number, slot, previous hash, checkpoint, then era, version and sizes), then the protocol. The range is
exclusive at the stability window from Origin, and otherwise at the anchor's slot plus one plus that window (`maxFor`,
`Shelley/Ledger/SupportsProtocol.hs:77, 127`, in ouroboros-consensus-cardano). A slot past it gives no verdict even
where the envelope would refuse. The body's hash and real size are the block's rules.

Two cases lie below the range. A header whose slot is before the anchor's has no forecast in the reference, whose
`forecastFor` requires a slot at or after it (`Forecast.hs:24-28`): the engine answers it from the envelope, which refuses
it, and that is the engine's own behaviour. A header between the anchor and its parent is within the range, and the
reference's envelope refuses it without needing the view (`HeaderValidation.hs:364-376`): a wrong number comes before a
stale slot. At or past the horizon there is no verdict, whatever else is wrong. The shared rule would answer
`EpochPrecedes` for an epoch before the anchor's, which is Scarab's own; the engine never reaches it.

**Comparing is not chain selection.** `compare` is `preferAnchoredCandidate` with no Peras weights
(`Util/AnchoredFragment.hs:167-215`). The reference then validates the candidate's bodies and may end elsewhere. An empty
candidate is kept away; a selection with no block after its immutable tip loses to any candidate with another tip, for
the reason `Longer`, whose own side may be Origin. Tips of two Shelley-based eras are compared by the later era's rule; a Byron tip
and a Shelley-based one of equal number have no tiebreaker (`Cardano/CanHardFork.hs:176-181`).

### Refused means the reference refuses

The rules' error type also carries this build's own problems. One total match sorts them, with no default case:

| Outcome of the rules | Result |
|---|---|
| Block number, slot, previous hash, checkpoint, era, version and size limits | `Refused` |
| Praos and TPraos failures of the certificate, KES, counter, VRF, registration, overlay and leader threshold | `Refused` |
| The bytes do not decode as a header of the era | `Malformed` |
| A limit of this build's reader stopped the decoding | No verdict: unreadable |
| An era of a later stage, or one the context's build does not run | No verdict: unsupported yet, before decoding |
| The slot is at or past the horizon | No verdict: beyond the forecast |
| The anchor is not on the candidate, or does not fit it; its forecast is in an era before the parent's, and the envelope holds | No verdict: the anchor |
| The ledger has a pool's stake without its VRF key or the key without the stake, or no genesis delegation for an active overlay slot, and that is why the rules refuse | No verdict: the anchor |
| A crypto provider failed | No verdict: provider |
| A 64-bit result that does not fit, which the reference would wrap or, for a successor, not have: the horizon, the header's slot plus the nonce window, the next epoch's first slot, the number and the slot after the parent's | No verdict: out of range |
| The state is of another protocol, a word does not fit, a threshold's own input is malformed, or a case of Byron, Praos2 or the handover arrives | No verdict: defect |
| An exception, exhausted stack included | No verdict: thrown |

### What is checked, and what stays the caller's obligation

- The context takes each constant from one place: the active slot coefficient and epoch length from the geometry, the KES
  constants from the globals. It refuses a globals value that contradicts the geometry; a rollback limit below 1; a
  Shelley k that does not fit in 32 bits, where the reference's voting threshold wraps
  (`Shelley/ShelleyHFC.hs`, `shelleyTransition`); the Leios and 12.0 builds, and a highest major version other than the
  releases' 11, until stage 3. It also refuses twice a stability window that does not fit in 64 bits, which the reference
  wraps, epochs or KES periods of no slots, epochs of more than 2^63 slots, where the overlay schedule wraps, and a configured checkpoint whose hash is not of 32 bytes. The version is the one the configuration advertises, before the node's own limit of 11 is
  applied to it: with experimental hard forks a TPraos header is judged differently.
- `Selection.start` takes the checkpoint with the first Shelley epoch when the configuration leaves the Byron span to be
  learned, as mainnet's and preprod's do, and resolves with it both the geometry and the globals' first epoch. It refuses:
  a tip whose slot, number or hash does not fit its width (`BlockRef.point` saturates a slot); in stage 1 a tip in Byron's
  slots or a boundary block; a protocol state whose last slot is not the tip's, or with a nonce that is
  not of 32 bytes; one of PBFT or Praos2. Origin has a rule of its own: no last slot, and a chain that starts in Shelley.
- `extend` refuses an anchor whose ledger epoch is after its tip's. It can be before: the first block after an epoch
  without blocks leaves the ledger behind (`Shelley/Rules/NewEpoch.hs:150-157`). The ledger's system start and the
  hard-fork combinator's can differ, and are not compared.
- **It cannot check** that the anchor's ledger is the one that chain produces, that its pools' shares and keys and its
  genesis delegations could come from a chain (a share its pool does not have can end in an ordinary refusal), that
  `afterVoting` is right, that an anchor at Origin is of the same network, or that the checkpoint given to `start` is a
  real one. `Checkpoint.origin` gives the state of a chain that has no block.

### As built

Stage 1 differs from the proposal in these points. The last two came from the review of the code:

- **A checkpoint holds the reference's chain-dependent state alone.** The node keeps two things beside it: the epoch it
  was last ticked to, which the engine takes from the block's slot, and TPraos's previous epoch nonce, which no header
  rule reads. So a caller can start from what `cardano-cli query protocol-state` answers, and there is no epoch to
  check.
- **Twice the stability window is checked once**, by the context: it is a constant of the configuration.
- **A preference has its own reasons**, since a selection at Origin has no block number for `Longer`.
- **A limit of this build's reader is no verdict**, as in `ledger-engine`.
- **An old anchor cannot take a chain back an era.** An anchor can still reach the header's slot when the parent, judged
  from a later one, is already an era further. The reference takes a ledger view never to be behind the state
  (`State/Types.hs:74-83`), so there is no verdict. A header the envelope refuses stays refused there, as the reference
  checks that first.
- **Chains are joined only where their states agree**, not only their blocks.

## 3. What changes in `node` and `consensus` first

### Four corrections to the node's rules

The review found that the header rules the node runs differ from the reference in three places, each confirmed in the
pinned source, and a test of the second found a fourth, in the ledger's tick. They are corrected where they are, before
anything moves. A forecast enters one era at most; the tick enters every era that is due, which genesis and the forger's
block need too:

| Now | The reference | When it shows |
|---|---|---|
| `HeaderProtVerTooHigh` is part of the header's envelope ([#935](https://github.com/KD5UJC-XYZ/scarab/issues/935)) | Conway's BBODY checks it (`Conway/Rules/Bbody.hs:293-312`); the header passes | A mainnet Conway header two major versions ahead: its block is refused either way, at another stage |
| `eraOf` takes every transition due by the header's epoch | A forecast crosses one (`oneForecast`, `HardFork/Combinator/Ledger.hs:499-515`) | Two eras configured to start within one forecast |
| `paramsNextEpoch` takes an update that is only potential | TICKF takes a definite one, made definite only from the slot of no return of the *header's* epoch (`Shelley/Rules/Tick.hs:149-155`, `State/Governance.hs`) | The epoch's only block so far is its first and comes after its slot of no return, and the header is in the next epoch before *that* epoch's. From there on the update counts |
| `Hfc.tickWithParent` stops in the era of a state already of the slot's epoch | `extendToSlot` compares slots only (`HardFork/Combinator/State.hs:219`) | Shelley and a later era configured to start in the same epoch after a Byron one |

### The move

As built: the move alters no behaviour, and `node` calls the code at its new place.

| From `node` | To `consensus` |
|---|---|
| The part of `ShelleyHeaderForecast` for the eras before Dijkstra: forecast, envelope limits and protocol rules of a Shelley-based header, its delayed check kept | `ShelleyHeaderRules` |
| `NodeHeaderRules.envelope`, with the checkpoints it closes over as a parameter | `HeaderEnvelope` |
| The six members of `EraRead` that these rules read: era, epoch, next epoch's parameters at a slot, pool distributions, the definite update's version, genesis delegations | the trait `LedgerForecast[E]`, which `EraRead` extends |
| Their implementations for a `NewEpochState`, with the conversions `EraRead.leaderPools` and `EraRead.genDelegsAt` | `MirrorForecast`, a trait that `MirrorEraRead` extends; `LeaderPools` and the forger call its conversions |

The last row lets a caller make an anchor from the `NewEpochState` a `ledger-engine` session holds.

**Stays in `node` in stage 1**: `NodeHeaderRules` and its state, Byron, the handover, `Praos2Headers`, the header clock,
`ChainRead` and `InEra`. Section 6 says which of them move later. The clock, `ChainRead` and `InEra` do not: they are how
the node reads its own state.

## 4. Decisions

| Decision | Chosen | Rejected, and why |
|---|---|---|
| Where the rules live | `consensus`, one copy | Copies in the engine, which drift from the node's |
| The four differences | Corrected first, in a change of their own | Corrected during the move: a move that also changes verdicts cannot be checked as one |
| How much moves at once | One stage's rules | All of `NodeHeaderRules` in one change: three protocols and a handover, reviewed together |
| Chains | `Selection` and `Candidate` | One chain type cut to k: it loses the fork's base |
| Later eras | New constructors and cases on the same types | A module or a chain type per era: a chain could not cross a boundary |
| Ledger input in stage 1 | A trait of six members | `NewEpochState`: a program with another ledger could not use the engine |
| Effects | Pure functions | An abstract `F`: nothing here has an effect |
| Module | A new one | A package of `consensus`: its class path has no check, and its API is the node's |

## 5. Acceptance

| Check | Expected | Evidence of |
|---|---|---|
| The node's header suites, before and after the move, changed in imports only | Pass | the move changes nothing |
| `fixtures/chain-dep`, from the reference's recorded answer at the first Shelley block: the other 739 headers to Conway | All valid, and the chain-dependent state equal to the reference's at the other 42 points | the reference, 11.1.3 |
| The 20 contiguous Alonzo blocks of `fixtures/preview`, from Origin | All valid | the public network's chain, which starts in a Shelley-based era |
| `fixtures/eras` and `fixtures/preprod`, from their first Shelley-based block | All valid, with the states full block application gives | the headers: the reference; the states: a regression check |
| Headers signed again after a change, so that the changed field alone is wrong, and several wrong at once | The first failure in the reference's order, as read from its source | the source; no recorded verdict |
| The corrections: a header at two majors ahead; two eras starting together with the anchor before both; limits that a potential update changes | Accepted; the first of the two eras; the current limits | the source; each test fails without its correction |
| Ledger anchors behind the parent, up to the last slot before the horizon and at it; an epoch without blocks | The same verdict; then no verdict | the source |
| `compare`: against `ChainSelection.decide` on generated forks; a candidate longer than the limit from a fork one block deep; a fork exactly at the limit and one past it; empty selections | Equal; a switch of depth 1; comparable, then not | the first: regression only; the others: the source |
| A candidate whose fork has become immutable while a later block is shared; one forked from a branch the selection then left | Comparable, at the depth from the newest shared block | the source |
| A fork abandoned and the other branch taken | The same header states; no longer comparable if the detour made a block after the shared one immutable | the engine |
| A wrong number together with a stale slot, below the horizon and at it; a slot before the anchor's | The number's refusal; no verdict; a refusal | the source for the first two |
| Every row of section 2's table; the row of defects by the match alone, since no input was found that reaches it | Its own result, never `Refused` for a problem of ours | the engine |
| Class path | Only `codec`, `crypto`, `protocol`, `uplc`, `plutus`, `ledger`, `consensus` and the module, by a check shown to fail on a planted dependency | the build |

**The first Shelley block is not covered in stage 1**: its parent and its ledger are Byron's. The altered headers are the
weakest rows: a recorded reference verdict for each needs a program linked against ouroboros-consensus. Until there is
one, the engine's compatibility entry says so.

## 6. The later eras

**What stage 1 must not fix in its types**, so that the later stages only add:

- A checkpoint holds a closed header state whose Byron and Praos2 cases join later. Byron's is more than a protocol state:
  the tip with its boundary flag as well. The learned first Shelley epoch belongs to the checkpoints on the Shelley
  side: a rollback into Byron drops it, so that another branch learns its own. The Shelley forecast of a Byron ledger does not: it is
  made from the anchor each time (section 6.1). The state's last slot is the block's at every checkpoint but Origin's and a
  Byron boundary block's, which leaves PBFT's last signed slot as it was: none, or an earlier one.
- The resolved epoch geometry belongs to a checkpoint, not to the context: two branches can learn different first Shelley
  epochs.
- The ledger anchor is a closed type from the start, with one case in stage 1, since the three kinds need different input.
- Refusals and missing verdicts are closed types. A new era adds cases, so a caller's exhaustive match stops compiling
  where it has a decision to make. That is wanted, and there is no published release to keep stable.

**Stage 2, Byron**, is section 6.1.

**Stage 3, Dijkstra.** `Praos2Headers`' header check moves to `consensus`, beside `Praos2` and `DijkstraCrossing`, which are
there. Its forecast reads the whole `NewEpochState` (snapshots and committee). In a build that runs Praos2, a Conway anchor
made from the six members alone can therefore validate Conway headers, but a header past the boundary gets no verdict,
for want of the whole state. The check of a relayed announcement stays in `node`. Evidence: the recorded chain of
`fixtures/dijkstra-devnet-w49`, 49 blocks across the fork, recorded under w49 and replayed under the node's pin:
`DijkstraHeaderRulesSuite` already runs its 13 Dijkstra headers through the node's rules. No fixture
holds a chain of headers of the 12.0 build, only its ledger snapshots (`fixtures/haskell-state-12.0`). The Leios build is a prototype that is re-pinned often, so this stage follows the node's pin and
promises no stability. A Dijkstra header of 11.1 and 11.2 stays without a verdict, as the node does not enter the era
under those builds.

After stage 3 the whole choice of a rule by era is in `consensus`, and `NodeHeaderRules` is what adapts the node's state to
it.

`ledger-engine` has the same goal; its stages are in
[its design](ledger-engine.md#9-the-remaining-eras). The two reach each era together where they can. Following one chain
with both also needs what neither has yet: applying a block's body, and ticking the ledger between blocks.

### 6.1 Stage 2 in detail

Proposed 2026-12-31. The reference is ouroboros-consensus 82ecba32 and cardano-ledger f649f975, read from source; no
recorded verdict of the reference stands behind the table of corrections.

**What the reference does.** A header is judged by the forecast of one ledger, and that ledger alone says in which era the
header has to be (`oneForecast`, `HardFork/Combinator/Ledger.hs:499-524`):

| The Byron ledger | The header's slot | Era of the view | Exclusive bound of the forecast |
|---|---|---|---|
| Its end is not known | any | Byron | the ledger's last slot + 1 + 2k (`Byron/Ledger/Ledger.hs:299-320`) |
| Its end is known | before the first Shelley slot | Byron | the same |
| Its end is known | from the first Shelley slot on | Shelley | the first Shelley slot + Shelley's stability window (`Cardano/CanHardFork.hs:421-470`) |

The two bounds are separate: with a configured end, slots between Byron's bound and the first Shelley slot can have no
view while later ones have one. At Origin the Byron ledger's last slot is 0, and after a boundary block it is that block's
slot, while PBFT's last signed slot stays where it was (`Chain/Block/Validation.hs:181-189`, cardano-ledger). The
bounds are 64-bit sums, and the first Shelley slot a 64-bit product. Where one does not fit the engine answers out of range,
as it does for Shelley's; the product is checked before it decides between the two views. Asking for a slot before the
ledger's last one breaks the forecast's precondition (`Forecast.hs:24-28`): the engine answers such a header from the
envelope, as for a Shelley ledger (section 2).

Past the bound the ChainSync client does not simply wait: it waits with its patience paused only while the validated part
of the candidate is preferred to our chain, and otherwise ends the session (`CandidateTooSparse`,
`MiniProtocol/ChainSync/Client.hs:1794-1889`). The engine answers that there is no forecast and leaves that decision to its
caller, as the node's header gate already does. If our chain leaves the candidate during the wait, the client looks for a
new intersection instead.

Within the bound the envelope comes first: number, slot, previous hash, checkpoint, then the era
(`HeaderValidation.hs:364-376`; `HardForkEnvelopeErrWrongEra`, `HardFork/Combinator/Ledger.hs:339-349`), then the era's own
envelope, which in Byron is the slot of a boundary block (`Byron/Ledger/HeaderValidation.hs:54-69`), then the protocol.

The end is known from the configured epoch, or from the ledger once the update to Shelley's version is stable
(`Byron/ByronHFC.hs`, `byronTransition`). The Shelley view from a Byron ledger is made of the Shelley genesis alone: its
parameters, its genesis delegations and no pools (`mkInitialShelleyForecast`). The chain-dependent state enters Shelley
with PBFT's last signed slot, no certificate counters, the hash of the Shelley genesis file as evolving, candidate and
epoch nonce, and the two others neutral (`Cardano/CanHardFork.hs:381-419`).

**Corrections in the node first.** Let B be Byron's bound, F the first Shelley slot and S Shelley's bound:

| Header, after a Byron parent | Now | The reference |
|---|---|---|
| Byron, end known, F or later, from B and before S | No forecast | Refused, for its era at the latest |
| Byron, end known, F or later, from S and before B: a Shelley window shorter than what is left of Byron's | Refused | No forecast |
| Shelley-based, end not known, before B | No forecast | Refused, for its era at the latest |
| Shelley-based, end known, before F, from B on | Refused | No forecast |
| Shelley-based, end known, before F and B | Refused as a transition, before the envelope | Refused by the envelope's first failure, for its era at the latest |
| A boundary block with a wrong slot, of the wrong era, with a forecast in both and no earlier failure | Refused for the slot | Refused for the era |

Where the node has no forecast it can also end the session as too sparse, so the rows matter for a peer in both
directions. Dijkstra headers of the Leios and 12.0 builds already take the right bound (`Praos2Headers.fromByron`), and keep
their path and diagnostics. The failures of a block's own entry into Shelley (`ShelleyEntry.of`) stay as they are.

Two further corrections:

- **A Byron header after a Shelley parent** is refused at once for want of a Byron ledger, also where the anchor is a Byron
  ledger or the slot is past the forecast. It gets the same treatment as above, from the anchor's forecast. Its envelope
  needs to know that the parent is of a later era: a boundary block then takes the next number, not the parent's
  (`HardFork/Combinator/Block.hs:248-268`). If the anchor's view is Byron's and the envelope holds, there is no PBFT state of
  the parent to go on from, and no verdict: the anchor is behind the parent. The anchor's own PBFT state is never used for it.
- **The Byron epoch's length where a chain starts in Shelley.** The node then decoded a peer's Byron header with epochs of
  one slot, where the reference takes the length from the Byron genesis, so the slot and with it the
  answer could differ. The length of the genesis goes to the decoder.
- **The Shelley view is made from the anchor each time.** The node keeps the translated Shelley ledger and the learned end in
  the header state and falls back on them while the anchor is in Byron. The reference keeps nothing and forecasts from the
  present intersection, which moves back when our chain switches forks; a Byron ledger there may not know the end yet, and
  then there is no Shelley view. This changes verdicts both ways: preprod's second Shelley header has none from the
  Origin ledger, whose bound is 4,321, where the node now judges it from the kept one; and a state read from a Shelley
  ledger, which has nothing kept, gets a view from a Byron anchor that knows the end. `NodeHeaderState.Shelley` loses its
  `translated` field. The learned first epoch stays: the epochs' slots need it, and a Shelley ledger does not say it.

A header state read from a ledger state did not name its parent in full, in any era, and the rules took what was missing
from the anchor: all of it after a Shelley parent, the block number after a Byron one. That was a defect of the node of its own, not of stage 2, and was corrected first, in #2058.

**As built (the corrections).** `ByronForecast` in `consensus` holds the table of the three views, and every header under a
Byron anchor goes through it: the range, `HeaderEnvelope`, the era, then Byron's or Shelley's rules. The envelope takes the
kind of the parent (`HeaderEnvelope.Parent`), so a boundary block after a Shelley parent has the next number.
`ShelleyHeaderRules.refuseByron` answers a Byron header under a Shelley anchor. `NodeHeaderState` keeps nothing of a ledger, and its Byron
case names the parent by one `BlockRef`; its Shelley case names the parent's era, and under a forecast of an earlier era a header
that passes the envelopes gets no verdict, as in the engine, from a Shelley anchor too. The other homes of the envelope's rule do not change: the engine gives a
Shelley parent always, and the chain of recent blocks, the imports and the finality oracle hold blocks already judged, whose
order they check alone. The length of the Byron epoch for a chain that starts in Shelley was corrected after them, on its own, as it
changes the decoder's input.

**The move.** No behaviour changes after the corrections, and `node` calls the code at its new place:

| From `node` | To `consensus` |
|---|---|
| `validateByron`'s bound, envelope, era and PBFT check | A new `ByronHeaderRules`, from a `ByronLedgerState` |
| `enterShelley`, every Shelley header of a Byron anchor | The same object, over `ShelleyHeaderRules` with a `LedgerForecast[Shelley]` made of `FromByron` |
| `NodeRules.entry` and its `Entry`, which also serve the block rules | `ShelleyEntry`, from the two things it reads of a `ByronState`: the learned epoch and the ledger |

**Stays in `node`**: `NodeHeaderState` and `NodeHeaderRules`, which choose the rule and read the node's state, and
`Praos2Headers.fromByron`, the crossing of the Leios and 12.0 builds, until stage 3.

**As built (the move).** `ByronHeaderRules.prepare` takes the ledger, its tip, the header, the verdict of the envelope of every
era and the chain-dependent state after the header's parent (`Parent`), and answers with the state after the header (`Next`), for a
Shelley-based header with the first Shelley epoch. Both name no block: the parent and the new tip stay the caller's.
On Leios and 12.0, `node` checks every Dijkstra header with Praos2's rules before it would call here; the headers of the other eras come here
on every build.

**In the engine**, cases are added and none changes:

- `LedgerAnchor.Byron(tip, ledger)` with a `ByronLedgerState`. Its tip carries the boundary flag, and its slot and number
  are the ledger's. At Origin there is no tip, and the ledger's slot and number are 0.
- `ChainState.Byron(pbft)`: the reference's chain-dependent state. The tip and its flag are the checkpoint's. At Origin no
  block is signed; at a main block the last signed slot is the block's; at a boundary block it is none or an earlier one.
  The window holds at most k signers, and its counts are made from it, not taken.
- `EncodedHeader` gets a constructor each for a Byron main and a boundary header, since the bytes do not say which they are. The slot needs
  the Byron epoch's slots, which the context has. The size hint of the wire is not asked for: no rule here reads it.
- The context takes, all or none, Byron's configuration, the Shelley genesis's translation context and the hash of the
  Shelley genesis file, which the context for the translation does not hold and the first Shelley nonces are. With none, a
  chain starts in a Shelley-based era, as now, and a Byron header, which can then not be read, gets no verdict: unsupported.
  It refuses a Byron k that is not the rollback limit, and a first Shelley epoch or a Byron epoch length that differs
  between the two.
- PBFT's failures and a boundary block's slot become refusals; both are sorted as this build's own problems today. A failed
  crypto provider and an anchor that does not fit stay without a verdict.
- `EncodedHeader(Era.Byron, bytes)`, which does not say the form, is no longer constructible.
- `Selection.start` takes a Byron tip, and Origin with the PBFT state that has no signer. A fork configured at epoch 0 starts
  in the era it leads to, as now.
- An anchor in Byron behind a Shelley parent is judged from what that anchor knows, by the rule above.
- With Byron configured, a Byron header under a Shelley anchor is refused within the anchor's forecast, for its era at the
  latest, and gets no verdict past it.

A selection holds both eras while the boundary is among its last blocks, so a rollback over it restores the PBFT state. Two
branches can learn different first Shelley epochs, which is why the epoch is the checkpoint's.

**Evidence.**

| Check | Expected | Evidence of |
|---|---|---|
| `fixtures/chain-dep`: all 789 headers from Origin on one selection | All valid, and the state equal to the reference's at the 43 recorded points, which are all Shelley or later: the PBFT states have no recorded answer | the reference, 11.1.3 |
| The Byron headers of `fixtures/preprod` and `fixtures/eras`, and preprod's first Shelley headers | All valid, with the node's states | the headers: the public network and the reference; the states: a regression check |
| Headers of both eras at F, B and S and one slot before each, with B before and after S, at Origin, the end known and not | The table's era and bound. After a boundary block nothing more is tested: the forecast is not given the PBFT state, so the last signed slot cannot enter it. What the header gate does where there is no forecast, with a preferred and a not preferred candidate, does not depend on the era, and `GenesisHeaderGateSuite` has it | the source |
| Byron main headers signed again with one part wrong, then two at once | The failure, and the order signature, last signed slot, delegate, threshold (`Protocol/PBFT.hs:333-363`). The last signed slot is tested at the rule: the envelope refuses first | the source |
| A Shelley parent with an anchor that moved back into Byron | Shelley headers: the view that anchor gives, or none. Byron headers: the envelope's failure, or no verdict as the anchor is behind the parent | the source |
| A rollback from Shelley into Byron, and another branch taken | The state and learned epoch of a replay of that branch alone | the engine |
| The node's header suites after the move, changed in imports only; its forge and follower suites; an `e2e` devnet from Byron | Pass | the move changes nothing |

**Order**: the header state's parent; the corrections above; the move; the engine's Byron. Each is a pull request. `ledger-engine`'s Byron session is
independent of them and follows.

## 7. What an outside user still lacks

The gaps of [`ledger-engine`](ledger-engine.md#7-what-an-outside-user-still-lacks): a short way to a ledger state,
published artifacts and a stable API. An emulator also needs ticking between blocks and a forger, neither of which is
here.

## 8. Order of work

1. The four corrections of section 3 in the node.
2. The move of section 3, with the node's suites unchanged.
3. The module for Shelley to Conway, its tests and its registers.
4. Stage 2: the Byron rules' move, then Byron here and in `ledger-engine`.
5. Stage 3: the Praos2 header check's move, then Dijkstra here and in `ledger-engine`.

Each is a pull request or more of its own. Stages 2 and 3 get their own section "as built", and an independent review of
their reference claims before their code.
