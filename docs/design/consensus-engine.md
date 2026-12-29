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

**In scope**: headers from Shelley to Conway, for the 11.1 and 11.2 builds.

**Not in this stage**: Byron, the Byron to Shelley handover, Dijkstra, Leios and Peras; block bodies; the wall clock
(`InFutureCheck`); ChainSync's and Genesis's policies (patience, density, the limit on eagerness); choosing among many
candidates and falling back when a body is invalid; forging; publishing. The node does not use the module; what they
share is in `consensus` (section 3).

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
  def at(context: ConsensusContext, tip: Option[BlockRef], ledger: LedgerForecast, afterVoting: Long)
      : Either[AnchorError, LedgerAnchor]

/** At most k blocks after an immutable tip, each with the header state after it. */
final class Chain private (...):
  def tip: Option[BlockRef]
  def extend(anchor: LedgerAnchor, era: Era, header: Bytes): Either[NoVerdict, HeaderVerdict]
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
([BYT-1](../design-rules.md#byt-1)); a decoded header could carry the hash of another.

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
| Byron or Dijkstra named as the era | `NoVerdict.Unsupported`, before decoding |
| The slot is at or past the horizon | `NoVerdict.BeyondForecast` |
| The anchor is not on the chain | `NoVerdict.AnchorElsewhere` |
| A crypto provider failed | `NoVerdict.Provider` |
| The state is of another protocol, a word does not fit, a threshold's own input is malformed, or a case of Byron, Praos2 or the handover arrives | `NoVerdict.Defect` |
| An exception, exhausted stack included | `NoVerdict.Thrown` |

A header whose slot is not after its parent's is answered from the envelope before any forecast. The reference's
forecast has a view for every slot before the horizon and its envelope then refuses
(`HeaderValidation.hs:364-376`); the shared rule instead answers `EpochPrecedes` when that slot is in an earlier epoch
than the anchor's, which is Scarab's own. With the anchor on the chain, no later slot can reach that case.

### What is checked, and what stays the caller's obligation

- `ConsensusContext.of` refuses: the Leios and 12.0 builds; a Byron span whose length is not known; a configuration that
  can enter Dijkstra; and a geometry and `LedgerGlobals` that disagree on the active slot coefficient, the epoch length,
  the first epoch or the stability window.
- `LedgerAnchor.at` refuses: an era outside Shelley to Conway; a ledger epoch other than that of the tip's slot; a tip in
  Byron; and a tip whose horizon does not fit in 64 bits, where the reference wraps and Scarab does not.
- `Chain.start` refuses a protocol state whose last slot or epoch is not the tip's, and one of PBFT or Praos2.
- **It cannot check** that the anchor's ledger is the one that chain produces, that its pool distributions are whole, that
  `afterVoting` is right, or that a protocol state given to `start` is the chain's. `ProtocolState.initial` gives the
  state of a chain that has no block.

## 3. What moves into `consensus`

The first commit moves code and changes no behaviour. Everything keeps its body; `node` calls it at its new place.

| From `node` | To `consensus` |
|---|---|
| `ShelleyHeaderForecast.prepareInEra`: forecast, envelope limits and protocol rules of a Shelley-based header | `ShelleyHeaderRules.prepare` |
| `NodeHeaderRules.envelope`: block number, slot, previous hash, checkpoint | `HeaderEnvelope.check` |
| The seven members of `EraRead` that `prepareInEra` reads: era, epoch, parameters, next epoch's parameters, pool distributions, the definite update's version, genesis delegations | the trait `LedgerForecast`, which `EraRead` extends |
| Their implementations for a `NewEpochState` in `MirrorEraRead` | `MirrorForecast`, to which `MirrorEraRead` delegates |

The last row lets a caller make an anchor from the `NewEpochState` a `ledger-engine` session holds.

**Stays in `node`**: `NodeHeaderRules` and its state, Byron, the handover, `Praos2Headers`, the header clock, `ChainRead`
and `InEra`. Moving those would touch about a hundred files for eras this stage leaves out.

## 4. Decisions

| Decision | Chosen | Rejected, and why |
|---|---|---|
| Where the rules live | `consensus`, one copy | Copies in the engine, which drift from the node's |
| How much moves | The rules of a Shelley-based header | All of `NodeHeaderRules`: Leios and Byron would come with it |
| Ledger input | A trait of seven members | `NewEpochState`: a program with another ledger could not use the engine |
| Effects | Pure functions | An abstract `F`: nothing here has an effect |
| Module | A new one | A package of `consensus`: its class path has no check, and its API is the node's |

## 5. Acceptance

| Check | Expected | Evidence of |
|---|---|---|
| The node's header suites, changed in imports only | Pass | the move changes nothing |
| `fixtures/chain-dep`: a chain of the reference's 740 Shelley to Conway headers through `extend` | All valid, and the state equal to the reference's `DebugChainDepState` answer at each of the 43 points | the reference |
| `fixtures/eras` and the Shelley-based headers of `fixtures/preprod` | All valid, with the states full block application gives | the reference accepted the headers; the states are a regression check |
| The same headers, one field altered each: number, slot, previous hash, issuer, VRF key, proof, output, certificate, KES signature | `Refused` or `Malformed`, for the same cause as `NodeHeaderRules` | regression only: no recorded reference verdict |
| An anchor several blocks behind, up to the last slot before the horizon and at it | The same verdict; then `BeyondForecast` | the rule as read |
| `compare` against `ChainSelection.decide` on generated forks, and its laws: never both ways, nothing preferred to itself | Equal | regression only |
| A fork, a rollback to its base and the other branch | The same chain as without the detour | the engine |
| Every case of section 2's table | Its own result, never `Refused` for a problem of ours | the engine |
| Class path | Only `codec`, `crypto`, `protocol`, `uplc`, `plutus`, `ledger`, `consensus` and the module, by a check shown to fail on a planted dependency | the build |

The altered headers are the weakest row. A recorded reference verdict for each needs a program linked against
ouroboros-consensus; until there is one, the engine's compatibility entry says so.

## 6. What an outside user still lacks

The gaps of [`ledger-engine`](ledger-engine.md#7-what-an-outside-user-still-lacks): a short way to a ledger state,
published artifacts and a stable API. An emulator also needs ticking between blocks and a forger, neither of which is
here.

## 7. Order of work

1. The move of section 3, with the node's suites unchanged: a pull request of its own.
2. The module, its tests and its registers: a second one.
