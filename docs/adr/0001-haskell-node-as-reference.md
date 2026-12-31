# 0001. The Haskell node is the reference design

- **Status**: Accepted
- **Date**: 2026-10-15
- **Issue**: [#82](https://github.com/KD5UJC-XYZ/scarab/issues/82)

## Context

Scarab must agree with the Haskell `cardano-node` on every block and on the ledger state, and should be
able to read and write the Haskell node's databases. Early on, the node had its own internal shapes and
was compatible only at its interfaces; adding a field to our own stake snapshot forced a 3-million-block
replay on preprod, and our database could not load a Haskell one.

## Decision

The Haskell node (ouroboros-consensus, cardano-ledger) is the reference design, not just the reference
behaviour. ~~Internal types follow the Haskell types (names, fields, nesting, the era indexing), the
on-disk and on-wire formats are the Haskell formats, and each mirrored item cites the upstream file and
line at a pinned version.~~ ([amended 2026-11-14](#amendment-2026-11-14-what-mirroring-means)) ~~Where Scala allows a real improvement (a typed gap or residue instead of a
silent default, derived fields checked on decode, a stricter type), it is taken and the reason is
written down.~~ ([superseded](#amendment-2026-10-25-no-deviation-without-prior-owner-approval))

## Consequences

- Comparisons with the Haskell node become byte comparisons (ledger-state files, query answers).
- Importing and exporting Haskell snapshots and Mithril fast start become reachable.
- Upstream changes are followed by re-pinning sources and diffing, not by reverse engineering.
- ~~Networking is the stated exception ([0008](0008-networking-mirrors-ouroboros-network.md)).~~
  ([superseded](#amendment-2026-10-25-no-deviation-without-prior-owner-approval))

## Amendment (2026-10-25): no deviation without prior owner approval

This supersedes the struck-through sentence of the decision, "Where Scala allows a real improvement
… it is taken and the reason is written down". That wording was applied as permission to deviate,
which was never intended. Behaviour is mirrored exactly. Agents may not deviate from the reference
on their own accord: a deviation, even for a measured performance benefit or another strong reason,
needs the owner's explicit approval first, requested with clearly defined trade-offs and reasoning.
Only after that approval is it implemented, with a written reason that records the approval.
Existing code, earlier PRs, review notes and design documents are not approval. If exact fidelity
seems impossible, stop and ask the owner.

~~Networking is mirrored in structure and behaviour too
([0008](0008-networking-mirrors-ouroboros-network.md)).~~
([amended 2026-11-14](#amendment-2026-11-14-what-mirroring-means))

## Amendment (2026-11-04): exact diagnostic and refusal parity

The owner's direction supersedes the diagnostic-wording waiver recorded in
[#208](https://github.com/KD5UJC-XYZ/scarab/issues/208), including its folded continuation in
[#491](https://github.com/KD5UJC-XYZ/scarab/issues/491). Complete diagnostic and refusal presentation
is required reference fidelity, rather than optional work contingent on a consumer.

At each supported reference-facing interface, Scarab mirrors the pinned reference's complete
encoded refusal, embedded diagnostic text and corresponding CLI presentation for the same inputs
and configuration. Constructor names, field and failure order, escaping, Unicode, numeric forms,
whitespace and line layout are part of that comparison. This applies across mirrored subsystems;
there is no separate wording waiver for another printer. Existing explicitly approved deviations
outside this diagnostic-wording waiver retain their authority.

A staged implementation declares its exact coverage and records the remaining categories under
[#796](https://github.com/KD5UJC-XYZ/scarab/issues/796). Incomplete categories, missing captures and
provider-message fallbacks are not conformance passes. Comparisons have no diagnostic masks,
expected divergences or tolerance. Historical evidence retains the scope actually measured.

Scarab-specific service defects without a native rejection counterpart remain typed defects.
A presentation defect ends the affected connection under [ADR 0017](0017-fibers-end-with-values.md),
retaining its typed cause; it must not fabricate substitute rejection bytes. This does not excuse
an unimplemented reference diagnostic. If a required reference output is demonstrably variable or
otherwise impossible to reproduce, retain a minimal reproducer and proof of exposure, keep that
category incomplete, and bring the precise blocker to the owner. No agent may normalize it or
create another exception unilaterally.

[The implementation plan](../design/diagnostic-parity.md) defines the inventory, oracle and closure
work; this amendment is the authoritative policy.

## Amendment (2026-11-09): checked arithmetic and compatibility

The owner clarified the application of the [standing decision on reference bugs](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6747536849)
during review of [#849](https://github.com/KD5UJC-XYZ/scarab/pull/849). This procedure applies the
interoperability condition; it does not grant a blanket exception for inputs that trigger a bug.

Use checked or exact arithmetic to avoid accidental overflow and narrowing. At each affected
boundary, establish the reference behavior, reachability, and effect on consensus, persisted state,
wire data, or configuration. Preserve supported behavior unless a specific owner decision authorizes
the difference. Existing decisions apply within their recorded scope; they do not authorize unrelated
refusal, saturation, or no-verdict behavior.

Record the evidence and any applicable owner decision in the compatibility register and the pull
request's deviations table. If the effect on interoperability or the scope of an existing decision
is unclear, ask the owner before changing the boundary behavior. The approval requirement in the
2026-10-25 amendment continues to apply.

## Amendment (2026-11-14): the newest release, re-pinned in stages

The owner decided on 2026-11-14 which release of `cardano-node` is the reference, and how Scarab
moves to it. [The decision](#decision) names no release, so no words of it are superseded. The stages are tracked in
[#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002).

- **The newest release.** The reference is the newest release of `cardano-node`, a pre-release
  included, and never a release with known bugs: Scarab takes upstream's fixes and improvements.
  The target is therefore cardano-node 11.2.1 in place of 11.1.3. Its release on GitHub is marked
  as a pre-release, which its release notes say is not yet recommended for use on mainnet; the
  owner accepted that.
- **Re-pinned in stages, area by area.** The pins move one area at a time (networking; consensus and
  the node; ledger and Plutus), each in a stage of its own that amends the ADRs of its area that name
  11.1.3 or its packages (ADR 0008 for networking and ADR 0027 for Plutus among them). Until an
  area's stage lands, that area's pins stay at 11.1.3's, and its code, citations, fixtures, and the
  ADRs and decisions that name 11.1.3, stay in force. [`docs/data/reference-pins.json`](../data/reference-pins.json)
  registers both sets of pins.
- **Both reference builds are kept.** `--reference-build` keeps `11.1` (cardano-node 11.1.3), which
  reads 11.1.3 databases and state files and works with 11.1.3 peers, and gains `11.2` (cardano-node
  11.2.1), following [the playbook](../playbooks/add-a-reference-build.md). The default stays `11.1`
  until the later stages land; moving it is the owner's decision. Until then `11.2` is named and parsed,
  and every command refuses it at start, because its `state` layout is not read or written yet.
- **Node-to-client versions 16 to 22 stay offered.** cardano-node 11.2.1 offers node-to-client
  version 23 only: `NodeToClientVersion` has the one constructor `NodeToClientV_23`
  (cardano-diffusion 1.3.0.1, ouroboros-network 4646039f
  `cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs` 70-75, and its codec at 84-95),
  and its release notes list the removal of versions 16 to 22 among the changes of 11.2.0. Scarab
  keeps offering 16 to 22 beside 23, for backwards compatibility. This is an approved deviation from
  11.2.1, in force once node-to-client follows 11.2.1. At versions 16 to 22, which 11.2.1 does not
  define, a query is answered as the cardano-node 11.1.3 server answers it at that version; the
  [decisions register](../decisions.md#networking-and-local-clients) records it (#1002, 2026-11-15).

The target's revisions are those of the packages cardano-node 11.2.1 links, at the versions its
binary's link line names and the commits the CHaP metadata of each package records (typed-protocols,
which is released on Hackage only, at the commit of its version bump):

| Area | Packages | Revision |
|---|---|---|
| Node | cardano-node 11.2.1 | tag `11.2.1` at `90bc1cd9` |
| Ledger | the cardano-ledger packages | `29a7d656`, where each has the library source it was released from |
| Consensus | ouroboros-consensus 5.4.0.0 | `808e4005` |
| Networking | network-mux 1.0.0.0, ouroboros-network 2.0.0.0, cardano-diffusion 1.3.0.1 | `4646039f` |
| Networking | typed-protocols 1.2.2.0 | `4493962e` |
| Plutus | plutus 1.71.0.0 | `261766ad` |
| Cryptography | cardano-base 0.1.7.1, cardano-crypto-class 2.6.0.0, cardano-crypto-leios 0.3.0.0 | `5813d211`, `12168e4b`, `242f1ebd` |
| Configuration | cardano-config 2.2.3.0 | `6ab54503` |
| KES agent | kes-agent 1.4.0.0 | `44fdcec8` |

<a id="amendment-2026-11-14-what-mirroring-means"></a>
## Amendment (2026-11-14): what mirroring means

This refines the struck-through sentence of the decision on internal types and formats, and replaces the 2026-10-25
amendment's sentence on networking: networking falls under this general rule, which still mirrors structure by
default. Owner's decision, 2026-11-14 ([decisions register](../decisions.md#reference-fidelity));
[REF-6](../design-rules.md#ref-6) states the same rule.

- **Mirror by default.** In the network, consensus, ledger, Plutus and UPLC, and storage code, structure follows the
  reference at its pin: state machines, decision functions, data types and module boundaries. Each mirrored
  definition cites its upstream file and line.
- **Make every difference visible.** Give each mirrored definition an entry in the tracked correspondence map
  (docs/data/correspondence): its upstream counterpart at a pin, and its class (Mirror, Improvement, Deviation or
  Gap, as [REF-7](../design-rules.md#ref-7) classes a difference). List Scarab-only code in those areas as glue,
  with a reason. A change to a mapped definition updates its entry.
- **Differ internally only with evidence.** A definition whose structure differs from the reference's is allowed only
  where a differential test against the reference covers that behaviour: an exported reference corpus, an oracle,
  or a comparison with a running reference node. Its entry names that suite. Without such evidence, mirror the
  structure.
- **Do not copy reference defects.** A reference defect is an Improvement under
  [REF-1 to REF-4](../design-rules.md#ref), recorded in the map.
- **Keep observable behaviour within the four interoperability invariants** of REF-1 to REF-4:
  - every block, header and transaction gets the reference's validity verdict and the resulting ledger state;
  - everything Scarab sends decodes at the reference with the same meaning;
  - Scarab accepts what honest reference peers, clients and operators send;
  - inputs mean what they mean to the reference, and queries get the reference's answers.
- **Classify every difference from the reference** as a Mirror, an Improvement, a Deviation or a Gap, and record it as
  REF-7 says.
- **Use the reference's on-disk and on-wire formats** wherever a reference node or tool reads them.

## Amendment (2026-12-15): the 11.2 line moves to cardano-node 11.2.4

cardano-node 11.2.4 was released as a pre-release on 2026-12-14, the newest release of the 11.2 line. Under the
[2026-11-14 amendment](#amendment-2026-11-14-the-newest-release-re-pinned-in-stages) the `11.2` reference build
follows it, and the stages of [#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002) now target 11.2.4: that
amendment's table of 11.2.1's revisions stays as the record of where the line started. The node-to-client deviation
there stands unchanged: 11.2.4 still defines `NodeToClientV_23` alone (the same
`cardano-diffusion/api/lib/Cardano/Network/NodeToClient/Version.hs` at `f4bf3dd0`).

11.2.4 links new versions of the packages below; every other package of the earlier table is the one 11.2.1 links.
Its ledger is not one commit: cardano-ledger-conway 1.24.0.2 and cardano-protocol 0.2.0.3 were released from
branches of their own beside `29a7d656`, so the inventory watches them as slots of their own.

| Area | Packages | Revision |
|---|---|---|
| Node | cardano-node 11.2.4 | tag `11.2.4` at `20629111` |
| Ledger | cardano-ledger-conway 1.24.0.2 | `8af7a3a9` |
| Ledger | cardano-protocol 0.2.0.3 | `526942ec` |
| Ledger | the other cardano-ledger packages | `29a7d656`, as before |
| Consensus | ouroboros-consensus 5.5.0.0 | `88ae3dbc` |
| Networking | network-mux 1.2.0.0, ouroboros-network 2.1.1.0, cardano-diffusion 1.4.1.0 | `f4bf3dd0` |
| Cryptography | cardano-crypto-class 2.6.0.1 | `c42ce806` |

The two ledger releases return to 11.1's behaviour below protocol version 12: the Conway `HARDFORK` rule counts
the VRF key hashes as 11.1 counts them, and the Praos header is read by its earlier `RecD` decoders. The new
networking release carries the mux counters, directional ingress limits and the transaction-submission window
checks; [the re-pin inventory](../data/reference-inventory/Release11_2-90bc1cd9-20629111.json) decides each change and links the gaps to
#1002.

## Amendment (2026-12-25): a 12.0 build is planned for cardano-node 12.0.0

cardano-node 12.0.0 was released as a pre-release on 2026-12-24, so under the
[2026-11-14 amendment](#amendment-2026-11-14-the-newest-release-re-pinned-in-stages) it is the newest release and the
one to follow. On 2026-12-25 the owner decided that Scarab gains a reference build for it, `12.0`, following
[the playbook](../playbooks/add-a-reference-build.md) in the stages of
[#1979](https://github.com/KD5UJC-XYZ/scarab/issues/1979). This amendment records the plan and the target's revisions.
**Nothing in Scarab follows 12.0.0 yet:** `--reference-build` knows `12.0` and refuses it at start until its rules are
in; only its `state` and `tables` layout is implemented.

- **One build, `12.0`, following 12.0.0 at every version.** 11.3.0 gets no build of its own: the owner decided so on
  2026-12-25 ([record](https://github.com/KD5UJC-XYZ/scarab/issues/1979#issuecomment-8075875683)), knowing that
  the two do not behave alike everywhere. At protocol version 11 and below, reading the ledger source found no
  difference in the rules that validate blocks and transactions. At version 12 the rules differ: 11.3.0's `3fba3781`
  lacks the Leios committee's selection from the pool distribution (`b0dbc5474`) and the lifted limit on a multi-asset
  value (`61438f022`). At every version the two also pack a multi-asset value differently (`61438f022`), so their
  snapshots differ, and they answer some queries differently. The build will not act as 11.3.0 on these points.
- **The other builds stay.** `11.1`, `11.2` and the Leios build keep their pins and their behaviour. The default stays
  `11.1`, and moving it stays the owner's decision.
- **The build has a `state` layout of its own, `StateLayout.Node12`.** 12.0.0 writes its ledger snapshots in a new
  format: version 3 of the `state` file, and a packed form of the assets in `tables`. The layout is a storage format
  change ([FMT-1](../design-rules.md#fmt-1)), which the owner approved on 2026-12-25
  ([record](https://github.com/KD5UJC-XYZ/scarab/issues/1979#issuecomment-8075875683)) on the condition that it is checked
  on a file a running cardano-node 12.0.0 wrote. There is no migration: the other builds keep their layouts, and a
  `12.0` node starts from its own sync or from a 12.0 node's snapshot.

The target's revisions are the commits the CHaP metadata of each package records, at the versions the 12.0.0 release
notes list (typed-protocols, on Hackage only, stays at the 1.2.2.0 that 11.2.4 links, as the binary's strings name it):

| Area | Packages | Revision |
|---|---|---|
| Node | cardano-node 12.0.0 | tag `12.0.0` at `d9ee5c7a` |
| Ledger | cardano-ledger-shelley, -alonzo, -babbage, -conway, -dijkstra and -binary, cardano-protocol, cardano-data | `89d02d31` |
| Ledger | cardano-ledger-core 1.25.1.0, -api 1.17.1.0, -mary 1.13.0.1, -allegra 1.11.0.1 | `48bf9494`, a descendant of `89d02d31` |
| Ledger | cardano-ledger-byron, cardano-protocol-tpraos, small-steps | `3fba3781`, their library source unchanged at `89d02d31` |
| Consensus | ouroboros-consensus 6.1.0.0 | `ea09ca5b` |
| Networking | network-mux 2.0.0.0, ouroboros-network 3.0.0.0, cardano-diffusion 2.0.0.0 | `e1d9cb90` |
| Plutus | plutus 1.73.0.0 | `88917934` |
| Cryptography | cardano-crypto-class 2.7.0.0, cardano-crypto-leios 0.4.0.0 | `f779339b` |
| Configuration | cardano-config 5.0.0.0 | `a0a47d43` |
| KES agent | kes-agent 1.5.0.0 | `d6cf4f7c` |

The ledger packages of the table come from three commits. The library source of those released from `3fba3781` is the
same at `89d02d31`, but `48bf9494` also changes modules of packages that 12.0.0 links from `89d02d31`
(`Alonzo/Rules/Utxo.hs` and `Babbage/TxOut.hs` among them), so a citation names the commit its package was released
from. The table is not every package of the release: cardano-crypto-wrapper and vector-map, for example, come from
older commits of the ledger repository.

## Amendment (2026-12-29): cardano-node 11.2.4 is a stable release

The [amendment of 2026-12-15](#amendment-2026-12-15-the-112-line-moves-to-cardano-node-1124) calls 11.2.4 a
pre-release. Upstream no longer marks it as one: read on 2026-12-29, its
[release page](https://github.com/IntersectMBO/cardano-node/releases/tag/11.2.4) shows a release, the latest, and its
notes call it stable and recommend it for mainnet. The `11.2` build is therefore `Stable`. The word is in the help, the
start log and error messages; snapshots record the build's name alone, so no database changes. The pins stay as that
amendment lists them, and so does the default, `11.1`, whose change is the owner's decision.

## Amendment (2026-12-29): the 12.0 build starts

The rules, connections, configuration and Leios fetch of cardano-node 12.0.0 are implemented as `12.0`, so the refusal
at start that the [amendment of 2026-12-25](#amendment-2026-12-25-a-120-build-is-planned-for-cardano-node-1200)
describes is removed: every command that takes `--reference-build` takes `12.0`, except
`import-scalus-db`, which refuses it as it refuses the Leios build: it copies the immutable blocks alone, without the
endorser blocks that replaying a certifying block needs. What still differs from 12.0.0 is
listed on [#1979](https://github.com/KD5UJC-XYZ/scarab/issues/1979). The build is `PreRelease`, as upstream publishes
12.0.0 as a pre-release. The default stays `11.1`; moving it stays the owner's decision.

## Amendment (2026-12-30): the 12.0 line moves to cardano-node 12.0.1

cardano-node [12.0.1](https://github.com/IntersectMBO/cardano-node/releases/tag/12.0.1), tag `12.0.1` at `3d11801b`,
was released on 2026-12-26, again as a pre-release, and the `12.0` build is pinned at it. Compared with 12.0.0
(`d9ee5c7a`), it changes no Haskell source, no dependency bound and not `cabal.project`, so the other rows of the table of the
[amendment of 2026-12-25](#amendment-2026-12-25-a-120-build-is-planned-for-cardano-node-1200) hold for it, and what
Scarab's code, tests and documents say of 12.0.0's sources holds for 12.0.1's; those citations stay as they are. What
it changes is the Dijkstra genesis of mainnet, preprod and Preview, whose `minPoolMargin` is 0 and no longer 0.015, with
`DijkstraGenesisHash`; the files built into Scarab for `12.0` are the corrected ones. The build keeps its name and its
`state` layout, so no snapshot changes. The one
item of [the re-pin inventory](../data/reference-inventory/Release12_0-d9ee5c7a-3d11801b.json) is the package's version.
