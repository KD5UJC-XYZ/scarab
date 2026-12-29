<!-- SPDX-License-Identifier: Apache-2.0 -->
# Consensus engine: header rules, forks and rollbacks outside the node

**Status**: Proposal 2026-12-29, revised after an independent review, not implemented. Level 3: it moves header rules the
node runs. Tracked in [#2024](https://github.com/KD5UJC-XYZ/scarab/issues/2024).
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

A sketch; names may change, the distinctions may not.

```scala
/** The configuration, each constant held once. */
final class ConsensusContext private[engine] (...)
object ConsensusContext:
  def of(globals: LedgerGlobals, geometry: EpochGeometry, forks: HardForkConfig, rollbackLimit: Int,
      checkpoints: HeaderCheckpoints, verdicts: Verdicts): Either[ContextError, ConsensusContext]

/** A ledger state as far as header rules read one: the state after the block at `tip`. */
final case class LedgerAnchor[E <: EraTag](tip: Option[BlockRef], ledger: LedgerForecast[E], afterVoting: Word32)

/** A header's own bytes with the form they are in: an era's; in stage 2 also Byron's main and boundary forms. */
final class EncodedHeader private (...)

/** Our chain: an immutable tip that only moves forward, and at most `rollbackLimit` blocks after it. */
final class Selection private (...):
  def forkAt(point: Point): Either[ForkError, Candidate]
  def compare(candidate: Candidate): Either[NotComparable, Preference]
  def adopt(candidate: Candidate): Either[NotComparable, Adopted]    // the new selection, what became immutable
object Selection:
  def start(context: ConsensusContext, checkpoint: Checkpoint): Either[StartError, Selection]

/** A chain that forks from a selection: every header since the fork, none dropped. */
final class Candidate private (...):
  def extend(anchor: LedgerAnchor[?], header: EncodedHeader): Either[NoVerdict, HeaderVerdict]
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
part, and with it a ledger anchor there and a switch the reference makes. The reference keeps a candidate's fragment
from its intersection and applies k to what a switch rolls back. So a candidate keeps every header since its fork; only
adopting trims, and the immutable tip then moves forward for good. A selection holds no more than the limit, so no
switch can roll back more. A candidate whose fork is behind the immutable tip by then is not comparable.

**The rollback limit is its own input.** It is Byron's k, also on a chain that starts in Shelley (`ChainStoreK` in
`node`), while forecasts and nonces use Shelley's. A devnet can have 2160 and 10.

**The header is given as bytes.** A decoded one could carry another's hash. From Shelley to Conway the hash is over the
bytes received, and the KES signature is over the header body encoded again at its protocol version; the shared rules do
both. The era alone does not name the form: a Byron header is a main or a boundary one.

**The ledger is an anchor, not the tip's.** The reference forecasts the view of a header's slot from the ledger at the
newest intersection with its own chain (`MiniProtocol/ChainSync/Client.hs`, `projectLedgerView` and `checkValid`), so a
fork can be checked ahead of its bodies. The anchor's block must be on the candidate, from the selection's immutable tip
to the candidate's own.

**`extend` judges the header only.** Its order is the reference's: the anchor's place, then the forecast's range, then
the envelope (number, slot, previous hash, checkpoint, then era, version and sizes), then the protocol. The range is
exclusive at the stability window from Origin, and otherwise at the anchor's slot plus one plus that window (`maxFor`,
`Shelley/Ledger/SupportsProtocol.hs:77, 127`, in ouroboros-consensus-cardano). A slot past it gives no verdict even
where the envelope would refuse. The body's hash and real size are the block's rules.

A header whose slot is not after its parent's, within the range, is answered from the envelope without a view. The
reference makes the view lazily there and its envelope refuses (`HeaderValidation.hs:364-376`); the shared rule would
answer `EpochPrecedes` for an epoch before the anchor's, which is Scarab's own.

**Comparing is not chain selection.** `compare` is `preferAnchoredCandidate` with no Peras weights
(`Util/AnchoredFragment.hs:167-215`). The reference then validates the candidate's bodies and may end elsewhere. An empty
candidate is kept away; a selection with no block after its immutable tip loses to any candidate with another tip, for
the reason `Longer`, whose own side may be Origin. Tips of two eras are compared by the later era's rule.

### Refused means the reference refuses

The rules' error type also carries this build's own problems. One total match sorts them, with no default case:

| Outcome of the rules | Result |
|---|---|
| Block number, slot, previous hash, checkpoint, era, version and size limits | `Refused` |
| Praos and TPraos failures of the certificate, KES, counter, VRF, registration, overlay and leader threshold | `Refused` |
| The bytes do not decode as a header of the era | `Malformed` |
| An era of a later stage, or one the context's build does not run | No verdict: unsupported yet, before decoding |
| The slot is at or past the horizon | No verdict: beyond the forecast |
| The anchor is not on the candidate, or does not fit it | No verdict: the anchor |
| A crypto provider failed | No verdict: provider |
| A 64-bit sum the reference would wrap: the horizon, the header's slot plus the nonce window, the next epoch's first slot | No verdict: out of range |
| The state is of another protocol, a word does not fit, a threshold's own input is malformed, or a case of Byron, Praos2 or the handover arrives | No verdict: defect |
| An exception, exhausted stack included | No verdict: thrown |

### What is checked, and what stays the caller's obligation

- The context takes each constant from one place: the active slot coefficient and epoch length from the geometry, the KES
  constants from the globals. It refuses a globals value that contradicts the geometry; a rollback limit below 1; a
  Shelley k that does not fit in 32 bits, where the reference's voting threshold wraps
  (`Shelley/ShelleyHFC.hs`, `shelleyTransition`); the Leios and 12.0 builds, and a highest major version other than the
  releases' 11, until stage 3.
- `Selection.start` takes the checkpoint with the first Shelley epoch when the configuration leaves the Byron span to be
  learned, as mainnet's and preprod's do, and resolves the geometry with it. It refuses a protocol state whose last slot
  is not the tip's, and one of PBFT or Praos2.
- `extend` refuses an anchor of an era outside Shelley to Conway, or with a ledger epoch after its tip's. It can be
  before: the first block after an epoch without blocks leaves the ledger behind (`Shelley/Rules/NewEpoch.hs:150-157`).
- **It cannot check** that the anchor's ledger is the one that chain produces, that its pool distributions are whole, that
  `afterVoting` is right, that an anchor at Origin is of the same network, or that the checkpoint given to `start` is a
  real one. `ProtocolState.initial` gives the state of a chain that has no block.

## 3. What changes in `node` and `consensus` first

### Three corrections to the node's header rules

The review found that the rules the node runs differ from the reference in three places, each confirmed in the pinned
source. They are corrected where they are, before anything moves:

| Now | The reference | When it shows |
|---|---|---|
| `HeaderProtVerTooHigh` is part of the header's envelope ([#935](https://github.com/KD5UJC-XYZ/scarab/issues/935)) | Conway's BBODY checks it (`Conway/Rules/Bbody.hs:293-312`); the header passes | A mainnet Conway header two major versions ahead: its block is refused either way, at another stage |
| `eraOf` takes every transition due by the header's epoch | A forecast crosses one (`oneForecast`, `HardFork/Combinator/Ledger.hs:499-515`) | Two eras configured to start within one forecast |
| `paramsNextEpoch` takes an update that is only potential | TICKF takes a definite one, made definite only from the slot of no return of the *header's* epoch (`Shelley/Rules/Tick.hs:149-155`, `State/Governance.hs`) | An epoch whose only block so far is its first, near its end |

### The move

The next change moves code and alters no behaviour; `node` calls it at its new place.

| From `node` | To `consensus` |
|---|---|
| `ShelleyHeaderForecast.prepareInEra`: forecast, envelope limits and protocol rules of a Shelley-based header, its delayed check kept | a new object `ShelleyHeaderRules` |
| `NodeHeaderRules.envelope`, with the checkpoints and the Byron genesis hash it closes over as parameters | a new object `HeaderEnvelope` |
| The seven members of `EraRead` that `prepareInEra` reads: era, epoch, parameters, next epoch's parameters at a slot, pool distributions, the definite update's version, genesis delegations | the trait `LedgerForecast[E]`, which `EraRead` extends |
| Their implementations for a `NewEpochState`, with the conversions `EraRead.leaderPools` and `EraRead.genDelegsAt` | `MirrorForecast`; `MirrorEraRead`, `LeaderPools` and the forger call it |

The last row lets a caller make an anchor from the `NewEpochState` a `ledger-engine` session holds.

**Stays in `node` in stage 1**: `NodeHeaderRules` and its state, Byron, the handover, `Praos2Headers`, the header clock,
`ChainRead` and `InEra`. Section 6 says which of them move later. The clock, `ChainRead` and `InEra` do not: they are how
the node reads its own state.

## 4. Decisions

| Decision | Chosen | Rejected, and why |
|---|---|---|
| Where the rules live | `consensus`, one copy | Copies in the engine, which drift from the node's |
| The node's three differences | Corrected first, in a change of their own | Corrected during the move: a move that also changes verdicts cannot be checked as one |
| How much moves at once | One stage's rules | All of `NodeHeaderRules` in one change: three protocols and a handover, reviewed together |
| Chains | `Selection` and `Candidate` | One chain type cut to k: it loses the fork's base |
| Later eras | New constructors and cases on the same types | A module or a chain type per era: a chain could not cross a boundary |
| Ledger input in stage 1 | A trait of seven members | `NewEpochState`: a program with another ledger could not use the engine |
| Effects | Pure functions | An abstract `F`: nothing here has an effect |
| Module | A new one | A package of `consensus`: its class path has no check, and its API is the node's |

## 5. Acceptance

| Check | Expected | Evidence of |
|---|---|---|
| The node's header suites, before and after the move, changed in imports only | Pass | the move changes nothing |
| `fixtures/chain-dep`, from the reference's recorded answer at the first Shelley block: the other 739 headers to Conway | All valid, and the chain-dependent state equal to the reference's at the other 42 points | the reference, 11.1.3 |
| The 36 Conway headers of `fixtures/dijkstra-devnet-w49`, from Origin, under 11.1 | All valid | the reference's Leios build accepted them; the only chain here that starts in a Shelley-based era |
| `fixtures/eras` and `fixtures/preprod`, from their first Shelley-based block | All valid, with the states full block application gives | the headers: the reference; the states: a regression check |
| Headers signed again after a change, so that the changed field alone is wrong, and several wrong at once | The first failure in the reference's order, as read from its source | the source; no recorded verdict |
| The three corrections: a header at two majors ahead; two eras starting together with the anchor before both; limits that a potential update changes | Accepted; the first of the two eras; the current limits | the source; each test fails without its correction |
| Ledger anchors behind the parent, up to the last slot before the horizon and at it; an epoch without blocks | The same verdict; then no verdict | the source |
| `compare`: against `ChainSelection.decide` on generated forks; a candidate longer than the limit from a fork one block deep; a fork exactly at the limit and one past it; empty selections | Equal; a switch of depth 1; comparable, then not | the first: regression only; the others: the source |
| A fork abandoned and the other branch taken | The same header states; the same immutable tip unless the detour moved it | the engine |
| Every row of section 2's table | Its own result, never `Refused` for a problem of ours | the engine |
| Class path | Only `codec`, `crypto`, `protocol`, `uplc`, `plutus`, `ledger`, `consensus` and the module, by a check shown to fail on a planted dependency | the build |

**The first Shelley block is not covered in stage 1**: its parent and its ledger are Byron's. The altered headers are the
weakest rows: a recorded reference verdict for each needs a program linked against ouroboros-consensus. Until there is
one, the engine's compatibility entry says so.

## 6. The later eras

**What stage 1 must not fix in its types**, so that the later stages only add:

- A checkpoint holds a closed header state whose Byron and Praos2 cases join later. Byron's is more than a protocol state:
  the tip with its boundary flag, the pending Shelley state, the first Shelley epoch once learned and the translated
  Shelley forecast. A boundary block leaves PBFT's last signed slot as it was, so the check of the last slot is of the
  Shelley-based case only.
- The resolved epoch geometry belongs to a checkpoint, not to the context: two branches can learn different first Shelley
  epochs.
- The ledger anchor becomes one case of a closed type, since the three kinds need different input.
- Refusals and missing verdicts are closed types. A new era adds cases, so a caller's exhaustive match stops compiling
  where it has a decision to make. That is wanted, and there is no published release to keep stable.

**Stage 2, Byron.** `validateByron`, `enterShelleyEra` and the entry decision (`NodeRules.entry`, which reads a
`ByronState`) move from `node` to `consensus`. The forecast is exclusive at the ledger's last slot plus one plus 2k, and
past a known boundary at the first Shelley slot plus Shelley's window. The context gains the Byron and Shelley geneses.
One check connects a header to its parent, in Byron's terms too: only a boundary block after a main one repeats the
number, and only a main block after a boundary one may share its slot; across eras the slot always grows. The header is
read without the size hint only a network message carries. The review reads the reference as taking a main header at
Origin that names the genesis hash for one with a parent, where the node's envelope treats it as having none; that is
settled against the source, and corrected in the node if it holds, before the move. Evidence: the whole recorded chain of
`fixtures/chain-dep`, all 789 blocks from Origin on one selection, and the preprod Byron headers.

**Stage 3, Dijkstra.** `Praos2Headers`' header check moves to `consensus`, beside `Praos2` and `DijkstraCrossing`, which are
there. Its forecast reads the whole `NewEpochState` (snapshots and committee). In a build that runs Praos2, a Conway anchor
made from the seven members alone can therefore validate Conway headers, but a header past the boundary gets no verdict,
for want of the whole state. The check of a relayed announcement stays in `node`. Evidence: the recorded chain of
`fixtures/dijkstra-devnet-w49`, 49 blocks across the fork, recorded under w49 and replayed under the node's pin:
`DijkstraHeaderRulesSuite` already runs its 13 Dijkstra headers through the node's rules. Neither it nor any other fixture
records the 12.0 build. The Leios build is a prototype that is re-pinned often, so this stage follows the node's pin and
promises no stability. A Dijkstra header of 11.1 and 11.2 stays without a verdict, as the node does not enter the era
under those builds.

After stage 3 the whole choice of a rule by era is in `consensus`, and `NodeHeaderRules` is what adapts the node's state to
it.

`ledger-engine` has the same goal; its stages are in
[its design](ledger-engine.md#9-the-remaining-eras). The two reach each era together where they can. Following one chain
with both also needs what neither has yet: applying a block's body, and ticking the ledger between blocks.

## 7. What an outside user still lacks

The gaps of [`ledger-engine`](ledger-engine.md#7-what-an-outside-user-still-lacks): a short way to a ledger state,
published artifacts and a stable API. An emulator also needs ticking between blocks and a forger, neither of which is
here.

## 8. Order of work

1. The three corrections of section 3 in the node.
2. The move of section 3, with the node's suites unchanged.
3. The module for Shelley to Conway, its tests and its registers.
4. Stage 2: the Byron rules' move, then Byron here and in `ledger-engine`.
5. Stage 3: the Praos2 header check's move, then Dijkstra here and in `ledger-engine`.

Each is a pull request or more of its own. Stages 2 and 3 get their own section "as built", and an independent review of
their reference claims before their code.
