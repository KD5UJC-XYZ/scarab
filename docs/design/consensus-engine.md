<!-- SPDX-License-Identifier: Apache-2.0 -->
# Consensus engine: header rules, forks and rollbacks outside the node

**Status**: Proposal 2026-12-29, not implemented. Level 3: it moves header rules the node runs.
Tracked in [#2024](https://github.com/KD5UJC-XYZ/scarab/issues/2024).
**No persisted format changes** ([FMT-1](../design-rules.md#fmt-1)).

Pins: ouroboros-consensus 82ecba32 and cardano-ledger f649f975, unless a line says otherwise. Paths without a
package are under `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/`.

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
/** The configuration, checked once. */
final class ConsensusContext private[engine] (...)
object ConsensusContext:
  def of(config: PraosConfig, globals: LedgerGlobals): Either[ContextError, ConsensusContext]

/** A ledger state of a chain, as far as header rules read one: the state after the block at `tip`. */
final class LedgerAnchor private[engine] (...)
object LedgerAnchor:
  /** Of a ledger in a Shelley-based era before Dijkstra. Stages 2 and 3 add a constructor each. */
  def praos(context: ConsensusContext, tip: Option[BlockRef], ledger: LedgerForecast, afterVoting: Long)
      : Either[AnchorError, LedgerAnchor]

/** A header's own bytes with the form they are in: an era's; in stage 2 also Byron's main and boundary forms. */
final class EncodedHeader private (...)

/** At most k blocks after an immutable tip, each with the header state after it. */
final class Chain private (...):
  def tip: Option[BlockRef]
  def extend(anchor: LedgerAnchor, header: EncodedHeader): Either[NoVerdict, HeaderVerdict]
  def rollback(point: Point): Either[RollbackError, Chain]
object Chain:
  def start(context: ConsensusContext, tip: Option[ChainTip], state: ProtocolState): Either[ChainStartError, Chain]
  def compare(ours: Chain, candidate: Chain): Either[NotComparable, Preference]

enum HeaderVerdict:
  case Valid(next: Chain, immutable: Vector[BlockRef])
  case Refused(error: HeaderRefusal)
  case Malformed(error: ChainError)

enum Preference:
  case Keep
  case Switch(rollbackTo: Point, depth: Int, reason: ReasonForSwitch)
```

**One `Chain`, not a header state and a chain apart.** Only `extend` adds a block, so every block of a chain has passed
the rules from the state its parent left, and a caller cannot pair a header with another parent's state.

**The header is given as bytes.** Its hash and its signatures are over those bytes
([BYT-1](../design-rules.md#byt-1)); a decoded header could carry the hash of another. The era alone does not name the
form: a Byron header is a main or a boundary one.

**The ledger is an anchor, not the tip's.** The reference forecasts the view of a header's slot from the ledger at the
newest intersection with its own chain (`MiniProtocol/ChainSync/Client.hs`, `projectLedgerView` and `checkValid`), so a
fork can be checked ahead of its bodies. The anchor's point must be on the chain being extended: the immutable tip or
one of its blocks. Past the horizon there is no verdict: the exclusive bound is the anchor's slot plus one plus the
stability window (`maxFor`, `Shelley/Ledger/SupportsProtocol.hs:77, 127`, in ouroboros-consensus-cardano).

**`extend` judges the header only.** The body's hash and size are the block's rules and `ledger-engine`'s side. A caller
that applies bodies gives the anchor after each.

**Comparing is not chain selection.** `compare` is `preferAnchoredCandidate` with no Peras weights
(`Util/AnchoredFragment.hs:167-215`): it says which of two valid header chains is preferred. The reference then
validates the candidate's bodies and may end elsewhere. Its precondition, that the two intersect, is checked here:
without a common point in both windows the answer is `NotComparable`. As there, an empty chain of ours loses to any
candidate with another tip, and tips of two eras are compared by the later era's rule. `depth` is never above k, since
the window holds k blocks.

### Refused means the reference refuses

The rules' error type also carries this build's own problems. One total match sorts them, with no default case:

| Outcome of the rules | Result |
|---|---|
| Block number, slot, previous hash, checkpoint, era, version and size limits | `Refused` |
| Praos and TPraos failures of the certificate, KES, counter, VRF, registration, overlay and leader threshold | `Refused` |
| The bytes do not decode as a header of the era | `Malformed` |
| An era of a later stage, or one the context's build does not run | No verdict: unsupported yet, before decoding |
| The slot is at or past the horizon | No verdict: beyond the forecast |
| The anchor is not on the chain | No verdict: the anchor is elsewhere |
| A crypto provider failed | No verdict: provider |
| The state is of another protocol, a word does not fit, a threshold's own input is malformed, or a case of Byron, Praos2 or the handover arrives | No verdict: defect |
| An exception, exhausted stack included | No verdict: thrown |

A header whose slot is not after its parent's is answered from the envelope before any forecast. The reference's
forecast has a view for every slot before the horizon and its envelope then refuses
(`HeaderValidation.hs:364-376`); the shared rule instead answers `EpochPrecedes` when that slot is in an earlier epoch
than the anchor's, which is Scarab's own. With the anchor on the chain, no later slot can reach that case.

### What is checked, and what stays the caller's obligation

- The context's constructor refuses: the Leios and 12.0 builds; a Byron span whose length is not known; a configuration that
  can enter Dijkstra (these three until their stage); and a geometry and `LedgerGlobals` that disagree on the active slot coefficient, the epoch length,
  the first epoch or the stability window.
- The anchor's constructor refuses: an era outside Shelley to Conway; a ledger epoch other than that of the tip's slot; a tip in
  Byron; and a tip whose horizon does not fit in 64 bits, where the reference wraps and Scarab does not.
- `Chain.start` refuses a protocol state whose last slot or epoch is not the tip's, and one of PBFT or Praos2.
- **It cannot check** that the anchor's ledger is the one that chain produces, that its pool distributions are whole, that
  `afterVoting` is right, or that a protocol state given to `start` is the chain's. `ProtocolState.initial` gives the
  state of a chain that has no block.

## 3. What moves into `consensus`

The first commit moves code and changes no behaviour. Everything keeps its body; `node` calls it at its new place.

| From `node` | To `consensus` |
|---|---|
| `ShelleyHeaderForecast.prepareInEra`: forecast, envelope limits and protocol rules of a Shelley-based header | a new object `ShelleyHeaderRules` |
| `NodeHeaderRules.envelope`: block number, slot, previous hash, checkpoint | a new object `HeaderEnvelope` |
| The seven members of `EraRead` that `prepareInEra` reads: era, epoch, parameters, next epoch's parameters, pool distributions, the definite update's version, genesis delegations | the trait `LedgerForecast`, which `EraRead` extends |
| Their implementations for a `NewEpochState` in `MirrorEraRead` | `MirrorForecast`, to which `MirrorEraRead` delegates |

The last row lets a caller make an anchor from the `NewEpochState` a `ledger-engine` session holds.

**Stays in `node` in stage 1**: `NodeHeaderRules` and its state, Byron, the handover, `Praos2Headers`, the header clock,
`ChainRead` and `InEra`. Section 6 says which of them move later. The clock, `ChainRead` and `InEra` do not: they are how
the node reads its own state.

## 4. Decisions

| Decision | Chosen | Rejected, and why |
|---|---|---|
| Where the rules live | `consensus`, one copy | Copies in the engine, which drift from the node's |
| How much moves at once | One stage's rules | All of `NodeHeaderRules` in one change: three protocols and a handover, reviewed together |
| Later eras | New constructors and cases on the same `Chain` | A module or a chain type per era: a chain could not cross a boundary |
| Ledger input in stage 1 | A trait of seven members | `NewEpochState`: a program with another ledger could not use the engine |
| Effects | Pure functions | An abstract `F`: nothing here has an effect |
| Module | A new one | A package of `consensus`: its class path has no check, and its API is the node's |

## 5. Acceptance

| Check | Expected | Evidence of |
|---|---|---|
| The node's header suites, changed in imports only | Pass | the move changes nothing |
| `fixtures/chain-dep`: a chain of the reference's 740 Shelley to Conway headers through `extend` | All valid, and the state equal to the reference's `DebugChainDepState` answer at each of the 43 points | the reference |
| `fixtures/eras` and the Shelley-based headers of `fixtures/preprod` | All valid, with the states full block application gives | the reference accepted the headers; the states are a regression check |
| The same headers, one field altered each: number, slot, previous hash, issuer, VRF key, proof, output, certificate, KES signature | `Refused` or `Malformed`, for the same cause as `NodeHeaderRules` | regression only: no recorded reference verdict |
| An anchor several blocks behind, up to the last slot before the horizon and at it | The same verdict; then no verdict | the rule as read |
| `compare` against `ChainSelection.decide` on generated forks, and its laws: never both ways, nothing preferred to itself | Equal | regression only |
| A fork, a rollback to its base and the other branch | The same chain as without the detour | the engine |
| Every case of section 2's table | Its own result, never `Refused` for a problem of ours | the engine |
| Class path | Only `codec`, `crypto`, `protocol`, `uplc`, `plutus`, `ledger`, `consensus` and the module, by a check shown to fail on a planted dependency | the build |

The altered headers are the weakest row. A recorded reference verdict for each needs a program linked against
ouroboros-consensus; until there is one, the engine's compatibility entry says so.

## 6. The later eras

**What stage 1 must not fix in its types**, so that the later stages only add:

- `Chain` keeps its protocol state private and holds it as one closed type, whose Byron and Praos2 cases join later.
- The epoch geometry belongs to the chain, not to the context: a chain that starts in Byron can learn its first Shelley
  epoch only as it goes (`EpochGeometry.resolved`). In stage 1 the chain takes it from the context.
- `LedgerAnchor` is opaque with one constructor for each kind of ledger, since the three need different input.
- Refusals and missing verdicts are closed types. A new era adds cases, so a caller's exhaustive match stops compiling
  where it has a decision to make. That is wanted, and there is no published release to keep stable.

**Stage 2, Byron.** `validateByron`, `enterShelleyEra` and the entry decision (`NodeRules.entry`) move from `node` to
`consensus`, taking a Byron ledger state in place of a `ChainRead`. The anchor is a `ByronLedgerState`; the forecast is
exclusive at its last slot plus one plus 2k. The context gains the Byron genesis and the Shelley genesis the handover
needs. A boundary block repeats its predecessor's number, and Byron against Shelley has no tie-breaker: `VolatileChain`
and `ChainSelection` do both already. Evidence: the whole recorded chain of `fixtures/chain-dep`, all 789 blocks from
Origin on one `Chain`, and the preprod Byron headers.

**Stage 3, Dijkstra.** `Praos2Headers`' header check moves to `consensus`, beside `Praos2` and `DijkstraCrossing`, which are
there. Its forecast reads the whole `NewEpochState` (snapshots and committee), so its anchor is one of Conway or
Dijkstra and not a `LedgerForecast`: a program with another ledger must build that state. The check of a relayed
announcement stays in `node`. Evidence: the recorded chain of `fixtures/dijkstra-devnet-w49`, 49 blocks from Origin
across the fork, whose headers `LeiosHeaderChainSuite` already validates. The Leios build is a prototype that is
re-pinned often, so this stage follows the node's pin and promises no stability. A Dijkstra header of 11.1 and 11.2 stays
without a verdict, as those builds do not enter the era here.

After stage 3 the whole choice of a rule by era is in `consensus`, and `NodeHeaderRules` is what adapts the node's state to
it.

`ledger-engine` has the same goal; its stages are in
[its design](ledger-engine.md#9-the-remaining-eras). The two reach each era together where they can, so that a program
can follow one chain with both.

## 7. What an outside user still lacks

The gaps of [`ledger-engine`](ledger-engine.md#7-what-an-outside-user-still-lacks): a short way to a ledger state,
published artifacts and a stable API. An emulator also needs ticking between blocks and a forger, neither of which is
here.

## 8. Order of work

1. Stage 1: the move of section 3, with the node's suites unchanged; then the module, its tests and its registers.
2. Stage 2: the Byron rules' move, then Byron here and in `ledger-engine`.
3. Stage 3: the Praos2 header check's move, then Dijkstra here and in `ledger-engine`.

Each move is a pull request of its own that changes no behaviour, and stages 2 and 3 get their own section "as built" and
an independent review of their reference claims before their code.
