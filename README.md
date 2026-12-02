<p align="center">
  <img src="docs/assets/scarab-logo.png" alt="Scarab logo" width="200">
</p>

<h1 align="center">Scarab</h1>

<p align="center"><strong>A Cardano™-compatible node in functional Scala 3</strong><br>
tagless-final cats-effect · cats-mtl · checked against the Haskell node, block for block</p>

<p align="center">
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/ci.yml/badge.svg?branch=main"></a>
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/e2e.yml"><img alt="Devnet E2E (nightly)" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/e2e.yml/badge.svg"></a>
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/fuzz.yml"><img alt="Fuzz (nightly)" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/fuzz.yml/badge.svg"></a>
  <a href="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/cuddle-crosscheck.yml"><img alt="CDDL cross-check" src="https://github.com/KD5UJC-XYZ/scarab/actions/workflows/cuddle-crosscheck.yml/badge.svg?branch=main"></a>
  <br>
  <a href="https://github.com/KD5UJC-XYZ/scarab/releases"><img alt="Release" src="https://img.shields.io/github/v/release/KD5UJC-XYZ/scarab?include_prereleases&label=release"></a>
  <a href="LICENSE"><img alt="License: Apache-2.0" src="https://img.shields.io/badge/license-Apache--2.0-blue"></a>
  <img alt="Scala 3.9" src="https://img.shields.io/badge/scala-3.9-de3423">
  <img alt="Reference: cardano-node 11.1.3" src="https://img.shields.io/badge/reference-cardano--node%2011.1.3-0033ad">
  <img alt="Status: pre-release" src="https://img.shields.io/badge/status-pre--release-orange">
</p>

> [!WARNING]
> **Pre-release.** Scarab is under active development and has not had an external audit. Use it on testnets
> and devnets, or as a mainnet follower. Do not use it with mainnet funds or to run production stake pools.
> See [SECURITY.md](SECURITY.md).

Scarab is an independent implementation of a Cardano node, written so that it can be read and reasoned
about: effects are abstract (`F[_]`), domain errors are closed types raised through cats-mtl, the rules
are pure functions over values, and the algebras carry cats-laws and ScalaCheck properties. The
[Haskell node](https://github.com/IntersectMBO/cardano-node) is the reference: its types are the model
for ours, and its formats are what we read and write. Compatibility claims below are bounded by
the linked source comparisons, fixtures and recorded runs.

## What it does

| | |
|---|---|
| **Eras** | Byron (PBFT, ledger, update system) through Shelley, Allegra, Mary, Alonzo, Babbage and Conway, including the hard forks between them |
| **Consensus** | TPraos and Praos header validation (VRF, KES, operational certificates, nonces, leader schedule), chain selection, the hard-fork combinator |
| **Ledger** | Every Shelley-based rule set; native scripts and Plutus V1 to V3 (evaluator: Scarab's own, the `uplc` module, behind our own interface); all certificates; Conway governance (proposals, votes, DReps, ratification, enactment); the state is held in the Haskell node's own types (`NewEpochState`, `ExtLedgerState`, the hard-fork telescope), indexed by era so that a rule cannot touch another era's data |
| **Networking** | Node-to-node ChainSync, BlockFetch, TxSubmission2, KeepAlive and PeerSharing, client and server; inbound and duplex connections; the target-driven P2P governor ([as built](docs/design/peer-selection.md)) and connection manager; Ouroboros Genesis (GSM, LoE/GDD, LoP, ChainSync jumping, devoted fetching; [scope and limits](docs/compatibility/ouroboros-genesis.md)); serves a Haskell relay |
| **Node** | Persistent chain (immutable and volatile stores, ledger snapshots, a RocksDB UTxO set), mempool, Praos block forging in Conway (other eras: [#544](https://github.com/KD5UJC-XYZ/scarab/issues/544)), node-to-client LocalStateQuery / LocalTxSubmission / LocalTxMonitor / ChainSync |
| **Haskell formats** | Reads the Haskell ImmutableDB; reads and writes the Haskell ledger-state file byte for byte (see below) |

## Verified against the Haskell node

| Check | Result |
|---|---|
| **Preview ledger state (K1)** | At the first block of each captured Preview epoch, **1,451 of 1,451 epoch-boundary projections equal**, through Alonzo, Babbage and 806 Conway epochs; projection exclusions are explicit in the [compatibility matrix](docs/compatibility.md) |
| **Mainnet, genesis to tip (D6)** | One build, one uninterrupted run in Genesis mode from public relays: **14,278,170 blocks** through every era in 26 h 21 min, no restart and **0 ledger defect events**; at 21:29 UTC its tip block 14,278,203 equal to Koios ([performance section 73](docs/performance/mainnet-follower.md#73-mainnet-from-genesis-to-the-tip-on-one-build-uninterrupted-25)) |
| **Preprod, genesis to tip (C4)** | One build, one uninterrupted run: **5,295,553 blocks** through Byron and every Shelley-based era in 4 h 52 min, **0 errors**; tip equal to Koios |
| **Preview, genesis to tip** | 4,748,226 blocks in 3 h 37 min on one build, 0 errors; its 242 failing Plutus evaluations each equal to the chain's `is_valid`. A separate replay from genesis (4,758,521 blocks) evaluated 11,251,372 scripts, and its 242 invalid transactions are exactly the chain's ([evidence log](docs/compatibility/evidence-log-3.md)) |
| **Haskell ledger-state file** | The 40.6 MB Preview `state` file written by `cardano-node`, and a devnet `state` file of each era from Byron to Conway, decoded and **re-encoded byte for byte** |
| **Devnet scenarios** | Against Haskell nodes on a local cluster: Byron→Conway follow with per-era ledger comparisons (`e2e`), governance and Plutus load (`soak`), a Haskell relay fed only by Scarab (`relay`), Scarab forging as a stake pool (`pool`), node-to-client answers byte-compared (`ntc`) |
| **Preprod block production (H1a)** | The Scarab block producer forged a block in each of its first 7 leader slots of preprod epoch 321; 6 are on the canonical chain, checked against Koios ([#115](https://github.com/KD5UJC-XYZ/scarab/issues/115)) |
| **Plutus conformance** | The pinned `plutus-conformance` suite (plutus 1.70.0.0): 1,009 of 1,009 cases pass from their text programs and 906 of 906 from their Flat programs, with zero exclusions ([scope and corrections](docs/plutus-conformance.md)) |
| **Fuzzing** | Structured fuzzing, nightly, of the decoders of what peers, node-to-client clients and blocks send and of many stored formats; the paths without a target are listed in [the fuzzing page](docs/running/fuzzing.md) |

Real-data bugs found along the way are pinned by tests and listed in [docs/findings.md](docs/findings.md).
The full matrix distinguishes implemented features and bounded evidence from **remaining coverage**:
mainnet ledger identity, continuous preprod comparisons, broader upstream conformance, long-running
stability and independent security review ([docs/compatibility.md](docs/compatibility.md)). Governor,
Mithril and snapshot-interoperability evidence each have their own scope and exclusions there.

## Affiliation and trademark

Scarab is not affiliated with or endorsed by Input Output Global, Intersect, the Cardano
Foundation or EMURGO, and is not the Cardano node software they distribute. "Cardano" is used only to
describe protocol compatibility; it is a trademark of the Cardano Foundation, CHE-184.477.354,
Dammstrasse 16, 6300 Zug, Switzerland, in Switzerland and other countries. See [SECURITY.md](SECURITY.md),
[NOTICE](NOTICE) and [docs/licenses.md](docs/licenses.md#name-and-trademark-wording).

## In progress

- **Reference parity**: the audit of behavioural deviations recorded in the tree ([#474](https://github.com/KD5UJC-XYZ/scarab/issues/474)), input
  from a peer or a local client that stops the node ([#567](https://github.com/KD5UJC-XYZ/scarab/issues/567)), predicate failures accumulated in the
  reference's order ([#412](https://github.com/KD5UJC-XYZ/scarab/issues/412)), and the live-mirror sidecar gaps ([J3.1, #129](https://github.com/KD5UJC-XYZ/scarab/issues/129)).
- **Block production**: forging in every era the reference forges in ([#544](https://github.com/KD5UJC-XYZ/scarab/issues/544)), and the upstream
  KES agent as a separate process ([H2, #38](https://github.com/KD5UJC-XYZ/scarab/issues/38)).
- **Mainnet**: a full validation of every mainnet block from genesis ([D6, #25](https://github.com/KD5UJC-XYZ/scarab/issues/25)), a start from a
  Mithril snapshot that follows to the tip ([D9, #69](https://github.com/KD5UJC-XYZ/scarab/issues/69)), and long-run stability at the tip
  ([K4, #51](https://github.com/KD5UJC-XYZ/scarab/issues/51)).
- **Ouroboros Leios** (CIP-164): Scarab runs a block-producing stake pool (`SCRB1`) on the public Leios testnet,
  Musashi: it forges ranking blocks, announces the endorser blocks it forges with them, and votes on endorser blocks
  with its BLS12-381 key; the network has certified an endorser block it forged
  ([evidence log](docs/compatibility/evidence-log-6.md), [docs/leios.md](docs/leios.md)). The
  blocks are Scarab's own; it mirrors the protocol of the testnet's unstable prototype build
  (`--reference-build leios-rc-2026w47`), and devnet scenarios with Haskell Leios nodes cover following, voting and
  forging ([N4, #73](https://github.com/KD5UJC-XYZ/scarab/issues/73)).

Everything planned, with stable IDs, is in [docs/roadmap.md](docs/roadmap.md).

## How it is written

```scala
// The era is a type. A Conway ledger state carries Conway's certificate and governance state, and a
// rule written for one era does not compile against another's data.
final case class LedgerState[E <: EraTag](cert: CertState[E], utxo: UTxOState[E])

type GovState[E <: EraTag] = E match
  case Shelley => ShelleyGovState
  // ... Allegra, Mary, Alonzo, Babbage likewise
  case Conway  => ConwayGovState

// Capabilities, not concrete effects: configuration through Ask, typed failure through Raise.
def apply[F[_]: Monad](using Ask[F, MirrorEnv], Raise[F, MirrorError]): LedgerMirror[F]
```

- **Tagless final** at every effect boundary; `IO` appears only in `Main` and the tools.
- **Closed error types** raised with `Raise` and handled with `Handle`; no exceptions for domain errors,
  no stringly-typed control flow.
- **Original bytes kept**: what is hashed or signed is the bytes the reference hashes and signs, by default
  the bytes as received.
- **Exact arithmetic** (`Rational`) in the ledger; no floating point except where Haskell has it.
- **Laws and properties**: cats-laws, monocle-law and ScalaCheck properties on the algebras, codecs and state conversions.

The design is described in [docs/architecture.md](docs/architecture.md), the rules the code follows in
[docs/design-rules.md](docs/design-rules.md), and how to contribute in [CONTRIBUTING.md](CONTRIBUTING.md).

## Quick start

Docker and Python 3 are all the host needs; there is no host JDK or sbt. On x86_64 Linux,
[the Nix shell](docs/nix.md) can build and test instead (`nix develop`, then `bash scripts/sbtw check`);
preflight and the scenarios still use Docker.

```sh
# 1. The JDK image used to build and run
docker build -f docker/jdk.Dockerfile -t scarab-jdk:local .

# 2. Build and test: formatting check, compile with -Werror, every module's tests and scalafix
docker run --rm -v "$PWD":/work -w /work --user "$(id -u):$(id -g)" -e HOME=/work/.cache/home \
  scarab-jdk:local bash scripts/sbtw check node/runtimeClasspathFile

# 3. Follow a network from genesis (the JVM flags, every follow flag and the Preview example are in docs/running.md;
#    the -XX pair is the JIT workaround every Scarab JVM takes, docs/running/launcher.md)
mkdir -p "${SCARAB_DATA_DIR:-/tmp/scarab}"
docker run --rm -v "$PWD":/work -w /work --user "$(id -u):$(id -g)" \
  -v "<absolute config dir>:/config:ro" -v "${SCARAB_DATA_DIR:-/tmp/scarab}:/data" \
  scarab-jdk:local bash -c 'exec java --sun-misc-unsafe-memory-access=allow --enable-native-access=ALL-UNNAMED \
    -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges \
    -cp "$(cat node/target/runtime-classpath.txt)" \
    xyz.kd5ujc.scarab.node.Main follow --genesis-dir /config --peer "<host>:<port>" --db /data/db'
```

Replace the configuration-directory and peer placeholders before running step 3. The scenarios against the Haskell node also need the
reference image, built from the checksum-pinned official release ([docs/reference-image.md](docs/reference-image.md)):

```sh
python3 scripts/devnet.py --name my-scarab soak --seconds 480    # also e2e, relay, pool, ntc
python3 scripts/devnet.py --name my-scarab down
```

Run data goes to `${SCARAB_DATA_DIR:-/tmp/scarab}`, never into the checkout or your home directory.
What each scenario asserts is in [docs/running.md](docs/running.md).

## Modules

![Runtime module dependency graph](docs/assets/modules.png)

Arrows point from dependency to consumer; sbt enforces an acyclic graph. The diagram shows direct
compile dependencies of runtime modules; generation and test modules are listed below. Its
[Graphviz source](docs/assets/modules.dot) is kept beside the rendered image; `build.sbt` defines
the dependencies.

<details>
<summary>What each module holds</summary>

| Module | Contents |
|---|---|
| `codec` | CBOR with original-bytes preservation, `Bytes`, exact `Rational` |
| `crypto` | Blake2b, strict Ed25519, VRF (verify and prove), Sum6 KES, BLS12-381, operational certificates |
| `protocol` | Pure Ouroboros mini-protocol codecs and state machines |
| `network` | fs2 bearer, multiplexer, handshake, client and server roles of every mini-protocol |
| `uplc` | Scarab's own Plutus evaluator: the term model, the Flat decoder, the CEK machine, the builtins and their costing |
| `plutus` | The Plutus evaluator algebra and its adapter of the own evaluator (`uplc`) |
| `ledger` | Blocks, headers, genesis, transactions, the Byron to Conway rules, and the era-indexed Haskell-shaped state (`ledger.state`) |
| `consensus` | Praos, TPraos and PBFT, chain selection, the hard-fork combinator, header rules, the consensus side of the state (`consensus.state`) |
| `storage` | Immutable and volatile stores, ledger snapshots, the UTxO store, format migrations, the Haskell ImmutableDB reader and ledger-state codec |
| `node` | Peers, follower, relay, mempool, forging, node-to-client, query server, `Main` |
| `models-gen`, `models` | A CDDL parser and code generator; the models generated from the pinned upstream CDDL (a spike: used by tests, and its runtime by the ledger-state codec in `storage`) |
| `fuzz` | Structured fuzzing of the decoders ([coverage and gaps](docs/running/fuzzing.md)) |
| `warts` | The design rules' own WartRemover warts, which the compiler runs on the main sources of every module but `tools` and `warts`, generated code excluded |

Alongside: `fixtures/` (test vectors and captured chain data, each with its provenance), `scripts/`
(`devnet.py` scenarios, the pinned `sbtw` launcher), `docs/`.
</details>

## Documentation

| | |
|---|---|
| [Architecture](docs/architecture.md) | Layers, algebras, error model, data flow, on-disk formats |
| [Code map](docs/codemap.md) | Generated: module dependencies, and per package the entry points, test suites and owning decisions |
| [Running](docs/running.md) | Every `follow` flag, devnet scenarios, data directories, fuzzing |
| [Compatibility](docs/compatibility.md) | The matrix: what is checked against what, and what is not |
| [Findings](docs/findings.md) | What real chain data taught us, with the tests that pin it |
| [Project health](https://github.com/KD5UJC-XYZ/scarab/actions/workflows/project-health.yml) | Latest run's generated summary: main CI failures and recovery, recorded skips and baseline sizes |
| [Implementer notes](docs/implementer-notes.md) | Reference behaviours another node must replicate, and where the specification or CDDL differs from the reference |
| [Performance](docs/performance.md) | Sync numbers, profiles, memory and disk |
| [Roadmap](docs/roadmap.md) | Tracked work with stable IDs |
| [Process](docs/process.md) | How work moves from idea to done; the definition of done |
| [Playbooks](docs/playbooks/README.md) | Short recipes for recurring tasks |
| [Threat model](docs/security/threat-model.md) | Assets, trust boundaries, assumptions, invariants and existing regression controls |
| [External review brief](docs/security/external-review.md) | Proposed professional review scope, staged deliverables and quotation questions |
| [Decisions](docs/adr/README.md) | Architecture decision records |
| [Designs](docs/design/README.md) | Approved plans for large work, by stage |
| [Models](docs/models.md) | The CDDL generator and the models generated from it (a spike: tests and the ledger-state codec use it, the node does not yet) |
| [Leios](docs/leios.md) | Ouroboros Leios: the design note, and the build the public testnet runs, which Scarab follows and forges on |
| [Licences](docs/licenses.md) | Dependency licences, name and trademark wording |
| [Reference image](docs/reference-image.md) | Building the Haskell reference node image |
| [Changelog](CHANGELOG.md) | Changes by release |

## Contributing, security, licence

Contributions are welcome: read [CONTRIBUTING.md](CONTRIBUTING.md) (the build in Docker or the Nix shell, style rules, the
gates each kind of change must pass), [docs/process.md](docs/process.md) and the [Code of Conduct](CODE_OF_CONDUCT.md). Agent
sessions follow [AGENTS.md](AGENTS.md). Report
security problems as [SECURITY.md](SECURITY.md#reporting) describes. Never commit signing keys.

Licensed under [Apache-2.0](LICENSE). Third-party notices and fixture attributions are in
[NOTICE](NOTICE); resolved dependency licences in [docs/licenses.md](docs/licenses.md).
